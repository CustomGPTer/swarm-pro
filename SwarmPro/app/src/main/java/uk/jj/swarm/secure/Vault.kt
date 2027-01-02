// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.FileOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Swarm Pro 1.2: the app lock's PIN and the vault key, built the same way as Torus File Manager's vault.
 *
 *  - A random 256-bit vault key protects item records. New files also require their own Keystore keys.
 *  - The PIN never gets stored. Argon2id (64 MB, 3 passes; 32 MB, 4 passes on a phone short of memory) turns it into
 *    the key that wraps the vault key.
 *  - That wrapped record is then sealed by the phone's security chip ([ChipSeal]), so it can only be tried on this
 *    phone, where [Guard] makes each wrong PIN wait longer, and can erase everything after 10 if that is turned on.
 *  - Fingerprint unlock keeps a second copy of the vault key, wrapped by a chip key that only opens after a strong
 *    fingerprint or face match ([BioKey]).
 *
 * 1.4:
 *  - The sealed record has a new form ("SWPIDS02") with its kind authenticated inside the seal. A lock in that form
 *    expects the wrong-PIN record to exist: if the record is deleted, the longest wait applies instead of the count
 *    starting again. Locks made by earlier versions are re-sealed in this form on their next correct unlock.
 *  - On Android 15 and later the seal uses a key that also works only while the phone is unlocked.
 *  - The optional fingerprint step ("SWPIDP01") puts the sealed record inside one more layer whose key is wrapped
 *    by a chip key that needs a fingerprint, face or the phone's screen lock for every use ([PresenceKey]). The PIN
 *    or password can then only be tried after the phone has confirmed it's you.
 *  - New records require Android Keystore. Existing portable records are migrated after a successful unlock.
 *
 * The vault key is in memory only while Swarm Pro is unlocked, and is wiped when it locks.
 */
object Keyring {
    private val MAGIC = "SWPID001".toByteArray(Charsets.US_ASCII)
    private val SEALED = "SWPIDS01".toByteArray(Charsets.US_ASCII)
    private val BOUND = "SWPIDS02".toByteArray(Charsets.US_ASCII)
    private val PRESENCE = "SWPIDP01".toByteArray(Charsets.US_ASCII)
    private const val BOUND_CONTEXT = "swarmpro-identity-v2"
    private const val PRESENCE_CONTEXT = "swarmpro-identity-p1"
    private const val LAYER_AAD = "swarmpro-presence-layer"
    private val PROOF = "Swarm Pro vault v1".toByteArray(Charsets.UTF_8)
    private const val HEADER = 36           // magic 8, salt 16, memory/passes/lanes 12
    val KDF_CHOICES = listOf(Argon2.Params(65536, 3, 1), Argon2.Params(32768, 4, 1))

    @Volatile private var master: ByteArray? = null
    /** The fingerprint step's layer key, in memory only while Swarm Pro is unlocked. */
    @Volatile private var layer: ByteArray? = null
    @Volatile var epoch = 0L; private set
    private lateinit var app: Context
    lateinit var guard: Guard; private set
    /** Lighter Argon2id settings for the PC tests only, which make many keys. */
    @Volatile var testKdf: List<Argon2.Params>? = null
    /** Runs just before the vault key is wiped (so records kept under it can be written), and just after it is available. */
    @Volatile var beforeLock: (() -> Unit)? = null
    @Volatile var afterUnlock: (() -> Unit)? = null

    @Synchronized fun init(ctx: Context) {
        if (::app.isInitialized && app === ctx.applicationContext) return
        master?.fill(0); master = null; layer?.fill(0); layer = null
        app = ctx.applicationContext
        guard = Guard(File(app.filesDir, "secure/guard"), { SystemClock.elapsedRealtime() },
            { try { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1).toLong() } catch (e: Exception) { -1L } })
        guard.enforced = { enforcedIdentity() }
    }

    private fun idFile() = File(app.filesDir, "secure/identity")
    private fun seal() = Crypto.seal(app, "swarmpro-lock-v1", "swarmpro-lock-v2")
    private fun has(b: ByteArray, m: ByteArray) = b.size > m.size + 28 && b.copyOfRange(0, m.size).contentEquals(m)
    private fun head(): ByteArray = try { val f = idFile(); if (!f.isFile) ByteArray(0) else f.inputStream().use { i -> val b = ByteArray(8); if (i.read(b) == 8) b else ByteArray(0) } } catch (e: Exception) { ByteArray(0) }
    /** True when the stored record is one that requires the wrong-PIN record to exist. */
    private fun enforcedIdentity(): Boolean = head().let { it.contentEquals(BOUND) || it.contentEquals(PRESENCE) }

    val configured: Boolean get() = idFile().isFile
    val unlocked: Boolean get() = master != null
    /** True when the PIN record is sealed by the security chip (false only if the chip could not be used). */
    val chipBound: Boolean get() = head().let { it.contentEquals(SEALED) || it.contentEquals(BOUND) || it.contentEquals(PRESENCE) }
    /** True when unlocking needs the phone's fingerprint or screen lock before the PIN or password is tried. */
    val presenceRequired: Boolean get() = head().contentEquals(PRESENCE)

    /** Whether this phone's security chip can seal the lock record. Tried with a throwaway record; nothing is kept. */
    fun chipWorks(): Boolean = try {
        val s = seal(); val probe = Crypto.random(24)
        s.openBound(s.sealBound(probe, "swarmpro-probe"), "swarmpro-probe").contentEquals(probe)
    } catch (e: Exception) { false }

    sealed class Result {
        object Ok : Result()
        class Wrong(val waitMs: Long) : Result()
        class Wait(val waitMs: Long) : Result()
        object Erased : Result()
        object NoMemory : Result()
        object Unavailable : Result()
        /** The fingerprint step is on and the phone has not released its key: nothing was tried or counted. */
        object NeedPresence : Result()
    }
    private class EntryMismatch : Exception()
    class NotEnoughMemory : IOException("Not enough free memory to check it. Close other apps and try again.")
    class PresenceNeeded : IOException("Confirm with your fingerprint or screen lock first")

    private fun argon(pin: String, salt: ByteArray, p: Argon2.Params): ByteArray {
        val pw = pin.toByteArray(Charsets.UTF_8)
        try { return Argon2.hash(pw, salt, p, 32) } catch (e: OutOfMemoryError) { throw NotEnoughMemory() } finally { pw.fill(0) }
    }

    private fun build(key: ByteArray, pin: String): ByteArray {
        val salt = Crypto.random(16)
        var last: Throwable? = null
        for (p in testKdf ?: KDF_CHOICES) {
            try {
                val wrap = argon(pin, salt, p)
                try {
                    val header = MAGIC + salt + ByteBuffer.allocate(12).putInt(p.memoryKb).putInt(p.iterations).putInt(p.parallelism).array()
                    return header + Crypto.gcmEncrypt(key, wrap, aad(header)) + Crypto.gcmEncrypt(PROOF, key, "swarmpro-identity")
                } finally { wrap.fill(0) }
            } catch (e: NotEnoughMemory) { last = e; System.gc() }
        }
        throw last ?: NotEnoughMemory()
    }
    private fun aad(header: ByteArray) = "swarmpro-key-wrap-v1:" + header.joinToString("") { "%02x".format(it) }

    private fun wrappedLayer(b: ByteArray): ByteArray {
        require(has(b, PRESENCE)) { "The fingerprint step is not on" }
        val n = ((b[8].toInt() and 255) shl 8) or (b[9].toInt() and 255)
        require(n in 29..512 && b.size > 10 + n + 28) { "The PIN record is damaged" }
        return b.copyOfRange(10, 10 + n)
    }
    private fun withLayer(wrapped: ByteArray, l: ByteArray, portable: ByteArray): ByteArray =
        PRESENCE + byteArrayOf((wrapped.size ushr 8).toByte(), wrapped.size.toByte()) + wrapped + Crypto.gcmEncrypt(seal().sealBound(portable, PRESENCE_CONTEXT), l, LAYER_AAD)

    /** The form to keep: inside the fingerprint step's layer when that is on, otherwise sealed by the chip, or fail without changing the current record. */
    private fun store(portable: ByteArray) {
        val current = if (idFile().exists()) idFile().readBytes() else null
        val bytes = if (current != null && has(current, PRESENCE)) {
            val l = layer ?: throw PresenceNeeded()
            guard.ensure(); withLayer(wrappedLayer(current), l, portable)
        } else {
            guard.ensure()
            val sealed = seal().sealBound(portable, BOUND_CONTEXT)
            check(seal().openBound(sealed, BOUND_CONTEXT).contentEquals(portable))
            BOUND + sealed
        }
        Crypto.atomicWrite(idFile(), bytes)
    }
    private fun portable(l: ByteArray? = layer): ByteArray {
        val b = idFile().readBytes()
        return when {
            has(b, PRESENCE) -> { val key = l ?: throw PresenceNeeded(); val n = wrappedLayer(b).size; seal().openBound(Crypto.gcmDecrypt(b.copyOfRange(10 + n, b.size), key, LAYER_AAD), PRESENCE_CONTEXT) }
            has(b, BOUND) -> seal().openBound(b.copyOfRange(8, b.size), BOUND_CONTEXT)
            has(b, SEALED) -> seal().open(b.copyOfRange(8, b.size))
            else -> b
        }
    }

    /** Opens the vault key with [pin]; throws on a wrong PIN. Does not touch the wrong-PIN count. Also gives the password-only record. */
    private fun open(pin: String, l: ByteArray? = layer): Pair<ByteArray, ByteArray> {
        val b = portable(l)
        require(b.size >= HEADER + 60 + 28 && b.copyOfRange(0, 8).contentEquals(MAGIC)) { "The PIN record is damaged" }
        val bb = ByteBuffer.wrap(b, 24, 12)
        val p = Argon2.Params(bb.int, bb.int, bb.int)
        require(p.memoryKb in 8..1_048_576 && p.iterations in 1..10 && p.parallelism in 1..4) { "Unsupported PIN record" }
        val header = b.copyOfRange(0, HEADER)
        val wrap = argon(pin, b.copyOfRange(8, 24), p)
        try {
            // Only a mismatch in the credential-protected layer counts as an incorrect entry.
            // Keystore, storage, format and proof errors must never trigger destructive erasure.
            val k = try { Crypto.gcmDecrypt(b.copyOfRange(HEADER, HEADER + 60), wrap, aad(header)) }
            catch (_: javax.crypto.AEADBadTagException) { throw EntryMismatch() }
            try { proof(b, k) } catch (e: Exception) { k.fill(0); throw e }
            return k to b
        } finally { wrap.fill(0) }
    }
    private fun proof(b: ByteArray, k: ByteArray) {
        require(MessageDigest.isEqual(Crypto.gcmDecrypt(b.copyOfRange(HEADER + 60, b.size), k, "swarmpro-identity"), PROOF)) { "Wrong PIN" }
    }

    /** Sets up the lock with a new vault key (turning the app lock on). */
    fun create(pin: String) {
        synchronized(this) {
            val k = Crypto.random(32)
            check(!configured && Vault.count(app) == 0) { "An existing vault must be unlocked first" }
            layer?.fill(0); layer = null
            try { store(build(k, pin)) } catch (e: Exception) { k.fill(0); throw e }
            guard.succeeded()
            BioKey.disable(app); PresenceKey.delete()
            master?.fill(0); master = k; epoch++
        }
        try { afterUnlock?.invoke() } catch (e: Exception) { }
    }

    /** Tries a PIN. On success the vault key is in memory until [lockNow]. [layerKey] is the fingerprint step's key, when that is on. */
    fun unlock(pin: String, layerKey: ByteArray? = null, erase: (() -> Unit)? = null): Result {
        if (presenceRequired && layerKey == null) return Result.NeedPresence
        val wait = guard.remaining(); if (wait > 0) return Result.Wait(wait)
        val attempt = epoch
        val (k, record) = try { open(pin, layerKey) } catch (e: Exception) { return failedEntry(e, erase) }
        try { guard.succeeded() } catch (_: Exception) { k.fill(0); return Result.Unavailable }
        synchronized(this) {
            if (epoch != attempt || SecurePrefs.networkBlocked) { k.fill(0); return Result.Unavailable }
            master?.fill(0); master = k; epoch++
            layer?.fill(0); layer = if (presenceRequired) layerKey?.clone() else null
            // A record sealed the earlier way, or one the chip could not seal before, is stored again in the current form.
            val h = head()
            if (!h.contentEquals(BOUND) && !h.contentEquals(PRESENCE)) try {
                guard.ensure()
                val sealed = BOUND + seal().sealBound(record, BOUND_CONTEXT)
                check(seal().openBound(sealed.copyOfRange(8, sealed.size), BOUND_CONTEXT).contentEquals(record))
                Crypto.atomicWrite(idFile(), sealed)
            } catch (e: Exception) { }
        }
        try { afterUnlock?.invoke() } catch (e: Exception) { }
        return Result.Ok
    }
    /** Checks a PIN without unlocking anything new (to confirm it's you). Counts as a try. */
    fun verify(pin: String, erase: (() -> Unit)? = null): Result {
        val wait = guard.remaining(); if (wait > 0) return Result.Wait(wait)
        return try { open(pin).first.fill(0); guard.succeeded(); Result.Ok } catch (e: Exception) { failedEntry(e, erase) }
    }

    private fun failedEntry(e: Exception, erase: (() -> Unit)?): Result = when (e) {
        is NotEnoughMemory -> Result.NoMemory
        is PresenceNeeded -> Result.NeedPresence
        is EntryMismatch -> try {
            if (guard.failed() && erase != null && chipBound) {
                erase()
                if (SecurePrefs.recoveryRequired || SecurePrefs.inErasure) Result.Unavailable
                else { guard.resetAfterErase(); Result.Erased }
            } else Result.Wrong(guard.remaining())
        } catch (_: Exception) { Result.Unavailable }
        else -> Result.Unavailable
    }

    /** A new PIN for the same vault key. Needs Swarm Pro unlocked. */
    @Synchronized fun changePin(pin: String) { val k = master ?: error("Locked"); store(build(k, pin)) }

    /** Unlocks with a vault key released by a fingerprint. Not available while the fingerprint step is on, which makes the PIN compulsory. */
    fun unlockWith(k: ByteArray): Boolean {
        val ok = synchronized(this) {
            try { check(!presenceRequired); proof(portable(), k); master?.fill(0); master = k.clone(); epoch++; guard.succeeded(); true } catch (e: Exception) { false } finally { k.fill(0) }
        }
        if (ok) try { afterUnlock?.invoke() } catch (e: Exception) { }
        return ok
    }

    /** The fingerprint step's layer key as wrapped by the phone's authentication-bound chip key. */
    fun presenceWrapped(): ByteArray = wrappedLayer(idFile().readBytes())

    /**
     * Turns the fingerprint step on. [wrapped] is [l] as encrypted by the phone's authentication-bound chip key.
     * Needs Swarm Pro unlocked and the record sealed by the chip. Fingerprint-only unlock is turned off.
     */
    @Synchronized fun enablePresence(wrapped: ByteArray, l: ByteArray) {
        val k = master ?: error("Unlock Swarm Pro first")
        require(l.size == 32 && wrapped.size in 29..512)
        check(!presenceRequired) { "The fingerprint step is already on" }
        val p = portable(); proof(p, k)
        guard.ensure()
        val out = withLayer(wrapped, l, p)
        val n = wrappedLayer(out).size
        check(seal().openBound(Crypto.gcmDecrypt(out.copyOfRange(10 + n, out.size), l, LAYER_AAD), PRESENCE_CONTEXT).contentEquals(p)) { "The fingerprint step could not be verified" }
        Crypto.atomicWrite(idFile(), out)
        layer?.fill(0); layer = l.clone()
        BioKey.disable(app)
    }

    /** Turns the fingerprint step off again. Needs Swarm Pro unlocked. */
    @Synchronized fun disablePresence() {
        val k = master ?: error("Unlock Swarm Pro first")
        if (!presenceRequired) return
        val p = portable(); proof(p, k)
        val sealed = BOUND + seal().sealBound(p, BOUND_CONTEXT)
        Crypto.atomicWrite(idFile(), sealed)
        layer?.fill(0); layer = null
        PresenceKey.delete()
    }

    fun lockNow() {
        // Outside the monitor: the hook writes records with the vault key, on a path that can also be waiting for this monitor.
        if (master != null) try { beforeLock?.invoke() } catch (e: Exception) { }
        synchronized(this) { master?.fill(0); master = null; layer?.fill(0); layer = null; epoch++ }
        Vault.closeReaders()
        // 1.9.9: and nothing that was open is left in memory behind the lock.
        MemoryCare.afterLock(app)
    }

    /** A copy of the vault key for one job; the caller wipes it. Throws when locked. */
    @Synchronized fun key(): ByteArray = master?.clone() ?: throw IllegalStateException("Swarm Pro is locked")

    /** Removes the PIN record and the fingerprint keys (app lock turned off, or erased). */
    fun destroy() {
        lockNow()
        synchronized(this) {
            val aliases = listOf("swarmpro-lock-v1", "swarmpro-lock-v2", "swarmpro-bio-v1", "swarmpro-presence-v1")
            for (alias in aliases) {
                if (Crypto.testRun) {
                    val f = File(app.filesDir, "secure/test-$alias.key")
                    check(!f.exists() || f.delete())
                } else VaultItemKeys.deleteAndCheck(alias)
            }
            for (file in listOf(File(app.filesDir, "secure/bio"), idFile())) {
                check(!file.exists() || file.delete())
                check(!file.exists())
            }
        }
    }
}

/**
 * 1.4: the chip key behind the optional fingerprint step. It can only be used straight after a fingerprint, face
 * match or the phone's own screen lock (on Android 10, a fingerprint or face match only), so with the step on the
 * phone itself decides whether a PIN or password may be tried at all. If the phone's screen lock is removed,
 * Android deletes the key and the lock can no longer be opened.
 */
object PresenceKey {
    private const val ALIAS = "swarmpro-presence-v1"
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    fun delete() { if (!Crypto.testRun) try { store().deleteEntry(ALIAS) } catch (e: Exception) { } }

    /** Makes the key and returns a cipher for the prompt, to wrap the layer key. */
    fun enrolCipher(): Cipher {
        delete()
        fun spec(strongBox: Boolean): KeyGenParameterSpec {
            val b = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256)
                .setUserAuthenticationRequired(true)
                // Adding a fingerprint needs the phone's screen lock anyway, so it does not have to destroy this key (Android 11 and later).
                .setInvalidatedByBiometricEnrollment(Build.VERSION.SDK_INT < 30)
                .setIsStrongBoxBacked(strongBox)
            if (Build.VERSION.SDK_INT >= 30) b.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
            else @Suppress("DEPRECATION") b.setUserAuthenticationValidityDurationSeconds(-1)
            return b.build()
        }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val key = try { g.init(spec(true)); g.generateKey() } catch (e: Exception) { delete(); g.init(spec(false)); g.generateKey() }
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
    }

    /** What happened when the key was asked for. */
    sealed class Opening {
        class Ready(val cipher: Cipher) : Opening()
        /** The key has gone for good: the phone's screen lock was removed or reset. */
        object Lost : Opening()
        class Failed(val message: String) : Opening()
    }

    /** A cipher for the prompt, to release the layer key from [wrapped] (nonce then ciphertext). */
    fun openCipher(wrapped: ByteArray): Opening = try {
        val key = store().getKey(ALIAS, null) as? SecretKey
        if (key == null) Opening.Lost
        else Opening.Ready(Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, wrapped.copyOfRange(0, 12))) })
    } catch (e: KeyPermanentlyInvalidatedException) { Opening.Lost } catch (e: Exception) { Opening.Failed(e.message ?: "try again") }
}

/** Fingerprint or face unlock that releases the vault key, through a chip key that needs a strong match each time. */
object BioKey {
    private const val ALIAS = "swarmpro-bio-v1"
    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "secure/bio")
    fun enrolled(ctx: Context) = file(ctx).isFile
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun disable(ctx: Context) { file(ctx).delete(); if (!Crypto.testRun) try { store().deleteEntry(ALIAS) } catch (e: Exception) { } }

    /** A cipher to give the fingerprint prompt, to wrap the vault key. */
    fun enrolCipher(): Cipher {
        try { store().deleteEntry(ALIAS) } catch (e: Exception) { }
        val b = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256)
            .setUserAuthenticationRequired(true).setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= 30) b.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        else @Suppress("DEPRECATION") b.setUserAuthenticationValidityDurationSeconds(-1)
        val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(b.build()) }.generateKey()
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
    }
    /** After the prompt: saves the vault key wrapped by the fingerprint key. */
    fun finishEnrol(ctx: Context, c: Cipher) { val k = Keyring.key(); try { Crypto.atomicWrite(file(ctx), c.iv + c.doFinal(k)) } finally { k.fill(0) } }

    /** A cipher to give the fingerprint prompt, to release the vault key; null if fingerprint unlock isn't set up or was cancelled by new fingerprints. */
    fun unlockCipher(ctx: Context): Cipher? {
        val f = file(ctx); if (!f.isFile) return null
        return try {
            val b = f.readBytes()
            val key = store().getKey(ALIAS, null) as? SecretKey ?: run { disable(ctx); return null }
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, b.copyOfRange(0, 12))) }
        } catch (e: KeyPermanentlyInvalidatedException) { disable(ctx); null } catch (e: Exception) { null }
    }
    fun finishUnlock(ctx: Context, c: Cipher): Boolean = try { val b = file(ctx).readBytes(); Keyring.unlockWith(c.doFinal(b.copyOfRange(12, b.size))) } catch (e: Exception) { false }
}

/**
 * Data is encrypted in 1 MiB records for seeking. The PIN-protected .meta file
 * (or pending .box) encloses a separate Keystore envelope for each new item.
 * A pre-1.9 record remains readable without creating keys or changing its body.
 */
object Vault {
    const val BLOCK = 1024 * 1024
    private const val REC = 4 + BLOCK + 28
    class Item(val id: String, name: String, val size: Long, val added: Long, torrent: String, val autoSealed: Boolean = false,
               folder: String = "", hash: String = "", val index: Int = -1) {
        @Volatile var name = name; private set
        @Volatile var torrent = torrent; private set
        @Volatile var folder = folder; private set
        @Volatile var hash = hash; private set
        /** Which unlocked spell it was read in, when it came from the vault. */
        internal var epoch = Long.MAX_VALUE
        internal fun forget() { name = ""; torrent = ""; folder = ""; hash = "" }
    }

    /** Every item read from the vault that something in the app may still be holding. */
    private val read = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Item, Boolean>())
    /**
     * 1.9.9: blanks the names in every item read before [epoch]. Android's screen code can hold on to parts of a screen long
     * after it has gone, and this way what it holds says nothing. Opening the vault again reads them afresh.
     */
    internal fun forgetNames(epoch: Long) { synchronized(read) { read.filter { it.epoch < epoch }.forEach { it.forget(); read.remove(it) } } }

    private val state = Any()
    private val writing = mutableSetOf<String>()
    private val deleting = mutableSetOf<String>()
    private val readers = java.util.concurrent.ConcurrentHashMap.newKeySet<Reader>()
    private var wiping = false

    fun root(ctx: Context) = File(ctx.applicationContext.filesDir, "vault").apply { mkdirs() }
    fun count(ctx: Context): Int = synchronized(state) {
        val ids = root(ctx).listFiles()?.filter { it.extension in setOf("meta", "box", "delete") }
            ?.mapTo(mutableSetOf()) { it.nameWithoutExtension } ?: return@synchronized 1 // fail closed on unreadable vault
        ids.addAll(writing)
        ids.size
    }
    fun waiting(ctx: Context): Int = root(ctx).listFiles { f -> f.name.endsWith(".box") }?.size ?: 0
    private fun bodyAad(id: String, block: Long, n: Int) = "$id/body/$block/$n"

    internal fun available(ctx: Context, id: String): Boolean = synchronized(state) {
        VaultItemKeys.validId(id) && !wiping && id !in deleting && id !in writing &&
            !File(root(ctx), "$id.delete").exists() && File(root(ctx), "$id.data").isFile && File(root(ctx), "$id.meta").isFile
    }

    /** The per-item key is binary, never part of a String or a UI object. */
    private class Details(val fields: JSONObject, val contentKey: ByteArray?, val modern: Boolean) : AutoCloseable {
        override fun close() { contentKey?.fill(0) }
        fun item(id: String) = Item(id, fields.getString("name"), fields.getLong("size"), fields.optLong("added"),
            fields.optString("torrent"), if (modern) fields.getBoolean("auto") else fields.has("fk"),
            fields.optString("folder"), fields.optString("hash"), fields.optInt("index", -1)).also { it.epoch = Keyring.epoch; synchronized(read) { read.add(it) } }

        fun encode(id: String): ByteArray {
            val text = fields.toString().toByteArray(Charsets.UTF_8)
            if (!modern) return text
            val data = checkNotNull(contentKey) + text
            text.fill(0)
            return try { VaultItemKeys.wrap(id, data) } finally { data.fill(0) }
        }
    }

    private fun decode(id: String, record: ByteArray): Details {
        if (VaultItemKeys.wrapped(record)) {
            val data = VaultItemKeys.open(id, record)
            try {
                require(data.size > 32)
                val fields = JSONObject(String(data, 32, data.size - 32, Charsets.UTF_8))
                return Details(fields, data.copyOfRange(0, 32), true)
            } finally { data.fill(0) }
        }
        // Legacy manual files used the vault key directly. Legacy automatic
        // files stored a base64 content key inside the PIN-encrypted JSON.
        val fields = JSONObject(String(record, Charsets.UTF_8))
        val fk = if (fields.has("fk")) android.util.Base64.decode(fields.getString("fk"), android.util.Base64.NO_WRAP) else null
        require(fk == null || fk.size == 32)
        return Details(fields, fk, false)
    }

    private fun details(ctx: Context, id: String, key: ByteArray): Details {
        val plain = Crypto.gcmDecrypt(File(root(ctx), "$id.meta").readBytes(), key, "$id/meta")
        return try { decode(id, plain) } finally { plain.fill(0) }
    }

    fun find(ctx: Context, id: String): Item? {
        if (!available(ctx, id)) return null
        val epoch = Keyring.epoch
        val k = Keyring.key()
        MemoryCare.vaultUsed()
        return try {
            val item = details(ctx, id, k).use { it.item(id) }
            item.epoch = epoch
            item.takeIf { Keyring.epoch == epoch && available(ctx, id) }
        } catch (_: Exception) { null } finally { k.fill(0) }
    }

    fun list(ctx: Context): List<Item> {
        check(Keyring.unlocked) { "Swarm Pro is locked" }
        val epoch = Keyring.epoch
        val items = root(ctx).listFiles { f -> f.name.endsWith(".meta") }.orEmpty().mapNotNull { f ->
            if (Keyring.epoch != epoch) return emptyList()
            find(ctx, f.nameWithoutExtension)
        }
        return if (Keyring.epoch == epoch) items.sortedByDescending { it.added } else emptyList()
    }

    fun add(ctx: Context, src: File, torrent: String = "", progress: (Long) -> Unit = {}, hash: String = "", index: Int = -1): Item =
        seal(ctx, src, torrent, progress, hash, index, UUID.randomUUID().toString(), false)

    fun addBoxed(ctx: Context, src: File, torrent: String = "", progress: (Long) -> Unit = {}, hash: String = "", index: Int = -1,
                 id: String = UUID.randomUUID().toString()): String =
        seal(ctx, src, torrent, progress, hash, index, id, true).id

    /** Both entry points use the same content format and verification, including while locked. */
    private fun seal(ctx: Context, src: File, torrent: String, progress: (Long) -> Unit, hash: String, index: Int,
                     id: String, boxed: Boolean): Item {
        require(src.isFile) { "That file isn't there" }
        require(VaultItemKeys.validId(id))
        val epoch = Keyring.epoch
        val dir = root(ctx)
        val body = File(dir, "$id.data")
        val record = File(dir, if (boxed) "$id.box" else "$id.meta")
        val part = File(dir, "$id.partial")
        val pub = if (boxed) SealBox.publicKey(ctx) ?: throw IOException("Unlock Swarm Pro once before sealing.") else null
        val key = Crypto.random(32)
        var created = false
        var committed = false
        synchronized(state) {
            check(!wiping && !SecurePrefs.inErasure && id !in deleting && id !in writing)
            check(listOf("data", "meta", "box", "partial", "delete").none { File(dir, "$id.$it").exists() })
            check(!VaultItemKeys.exists(id))
            writing.add(id)
        }
        try {
            val size = src.length()
            val want = MessageDigest.getInstance("SHA-256")
            var total = 0L
            fun active() {
                check(!SecurePrefs.inErasure && (boxed || Keyring.unlocked && Keyring.epoch == epoch)) { "Sealing interrupted" }
            }
            active()
            FileOutputStream(part).use { destination ->
                val out = DataOutputStream(destination.buffered(BLOCK))
                PrivateDisk.input(src).use { input ->
                    val buf = ByteArray(BLOCK)
                    var block = 0L
                    try {
                        while (true) {
                            active()
                            var n = 0
                            while (n < BLOCK) {
                                val r = input.read(buf, n, BLOCK - n)
                                if (r < 0) break
                                if (r == 0) throw IOException("Could not read a download")
                                n += r
                            }
                            out.writeInt(n)
                            val chunk = if (n == BLOCK) buf else buf.copyOf(n)
                            try {
                                want.update(chunk)
                                out.write(Crypto.gcmEncrypt(chunk, key, bodyAad(id, block, n)))
                            } finally { chunk.fill(0) }
                            total += n
                            block++
                            progress(total)
                            if (n == 0) break
                        }
                    } finally { buf.fill(0) }
                }
                out.flush()
                destination.fd.sync()
            }
            require(total == size && src.length() == size) { "The file changed while it was being sealed" }
            val got = MessageDigest.getInstance("SHA-256")
            Reader(part, id, key.clone(), epoch, !boxed).use { r ->
                val b = ByteArray(BLOCK)
                var pos = 0L
                try {
                    while (pos < total) {
                        active()
                        val n = r.read(pos, b, 0, b.size)
                        check(n > 0)
                        got.update(b, 0, n)
                        pos += n
                    }
                    if (total == 0L) check(r.read(0, b, 0, 1) == -1)
                } finally { b.fill(0) }
            }
            require(MessageDigest.isEqual(want.digest(), got.digest())) { "The sealed copy didn't match. The original is untouched." }
            val fields = JSONObject().put("name", src.name).put("size", total).put("added", System.currentTimeMillis())
                .put("torrent", torrent).put("auto", boxed)
            if (hash.isNotEmpty()) fields.put("hash", hash).put("index", index)
            active()
            VaultItemKeys.create(id)
            created = true
            val details = Details(fields, key, true)
            val inner = details.encode(id)
            val outer = try {
                if (pub != null) SealBox.seal(pub, inner, id)
                else {
                    val master = Keyring.key()
                    try { Crypto.gcmEncrypt(inner, master, "$id/meta") } finally { master.fill(0) }
                }
            } finally { inner.fill(0) }
            synchronized(state) {
                active()
                check(!wiping)
                if (boxed) check(SealBox.publicKey(ctx)?.contentEquals(pub!!) == true)
                Crypto.atomicWrite(record, outer)
                check(MessageDigest.isEqual(record.readBytes(), outer))
                if (!part.renameTo(body)) throw IOException("Could not finish sealing")
                committed = true
            }
            return details.item(id)
        } finally {
            key.fill(0)
            try {
                if (!committed) {
                    if (created) VaultItemKeys.destroy(id)
                    listOf(part, body, record).forEach { check(!it.exists() || it.delete()) }
                }
            } finally { synchronized(state) { writing.remove(id) } }
        }
    }

    /** A sealed copy only commits when the synced partial is renamed to .data.
     * Active writers own their partials. A stopped writer never removed the source.
     */
    private fun cleanInterruptedSeals(dir: File) {
        val partials = dir.listFiles { f -> f.extension == "partial" }.orEmpty()
        for (part in partials) {
            val id = part.nameWithoutExtension
            if (!VaultItemKeys.validId(id)) continue
            synchronized(state) {
                if (wiping || id in writing || id in deleting || !part.isFile) return@synchronized
                // Check existence positively. Never destroy a committed key if
                // directory access failed or if a deletion owns the records.
                if (!java.nio.file.Files.notExists(File(dir, "$id.data").toPath()) ||
                    !java.nio.file.Files.notExists(File(dir, "$id.delete").toPath())) return@synchronized
                VaultItemKeys.destroy(id)
                for (file in listOf(File(dir, "$id.box"), File(dir, "$id.meta"), part)) {
                    java.nio.file.Files.deleteIfExists(file.toPath())
                }
            }
        }
    }

    /** Finish interrupted item removals and convert boxes under the current vault key. */
    fun adopt(ctx: Context): Int {
        val dir = root(ctx)
        try { cleanInterruptedSeals(dir) } catch (_: Exception) {
            uk.jj.swarm.Ui.say("An unfinished vault copy could not be cleared. Unlock again to retry.")
        }
        for (marker in dir.listFiles { f -> f.extension == "delete" }.orEmpty()) {
            val id = marker.nameWithoutExtension
            if (VaultItemKeys.validId(id) && !eraseItem(ctx, id, 0L, {})) {
                uk.jj.swarm.Ui.say("A vault deletion is still pending. Unlock again to retry.")
            }
        }
        val boxes = dir.listFiles { f -> f.extension == "box" }.orEmpty()
        if (boxes.isEmpty()) return 0
        val epoch = Keyring.epoch
        val k = Keyring.key()
        var n = 0
        try {
            for (b in boxes) try {
                val id = b.nameWithoutExtension
                if (!VaultItemKeys.validId(id)) continue
                if (Keyring.epoch != epoch || SecurePrefs.inErasure) break
                synchronized(state) {
                    if (wiping || id in writing || id in deleting || File(dir, "$id.delete").exists()) return@synchronized
                    if (!File(dir, "$id.data").isFile) {
                        // No partial means this is not a known interrupted seal.
                        // Preserve the record for recovery if storage is unavailable.
                        return@synchronized
                    }
                    val clear = SealBox.open(ctx, k, b.readBytes(), id)
                    try {
                        decode(id, clear).use { it.item(id) }
                        check(Keyring.epoch == epoch && Keyring.unlocked)
                        val meta = File(dir, "$id.meta")
                        val sealed = Crypto.gcmEncrypt(clear, k, "$id/meta")
                        Crypto.atomicWrite(meta, sealed)
                        check(MessageDigest.isEqual(meta.readBytes(), sealed))
                        check(b.delete())
                        n++
                    } finally { clear.fill(0) }
                }
            } catch (_: Exception) {
                uk.jj.swarm.Ui.say("A sealed download could not be opened. Its encrypted copy was retained.")
            }
        } finally { k.fill(0) }
        return n
    }

    /** The caller has approved a public copy. SafeExport owns destination cleanup. */
    fun export(ctx: Context, item: Item, dir: File, progress: (Long) -> Unit = {}): File =
        uk.jj.swarm.SafeExport.write(ctx, dir, item.name, item.size) { out ->
            reader(ctx, item).use { r ->
                val b = ByteArray(BLOCK)
                var pos = 0L
                try {
                    while (pos < item.size) {
                        val n = r.read(pos, b, 0, b.size)
                        if (n <= 0) throw IOException("Could not read the complete file")
                        out.write(b, 0, n)
                        pos += n
                        progress(pos)
                    }
                } finally { b.fill(0) }
            }
        }

    /**
     * All callers, including Pictures and Move out, use identical deletion. Keep
     * [wipeBody] for source compatibility. It can no longer weaken an operation.
     */
    @Suppress("UNUSED_PARAMETER")
    fun remove(ctx: Context, item: Item, wipeBody: Boolean = true, progress: (Long) -> Unit = {}): Boolean =
        eraseItem(ctx, item.id, item.size, progress)

    private fun eraseItem(ctx: Context, id: String, size: Long, progress: (Long) -> Unit): Boolean {
        if (!VaultItemKeys.validId(id)) return false
        synchronized(state) {
            if (wiping || id in writing || !deleting.add(id)) return false
        }
        try {
            // Do not hold state when entering the grant or reader monitors.
            ExpiringShareProvider.revokeItem(ctx, id)
            closeReaders(id)
            uk.jj.swarm.ui.Pictures.wipe()
            val dir = root(ctx)
            val marker = File(dir, "$id.delete")
            val files = listOf("data", "meta", "box", "partial").map { File(dir, "$id.$it") }
            check(files.all { !it.exists() || it.isFile })
            if (!marker.exists()) {
                val flag: Byte = if (VaultItemKeys.exists(id)) 1 else 0
                Crypto.atomicWrite(marker, byteArrayOf(flag))
            }
            val flag = marker.readBytes().single().toInt()
            check(flag in 0..1)
            VaultItemKeys.destroy(id)
            for (file in files) {
                if (flag == 0 && file.isFile) {
                    // Legacy ciphertext could depend on a shared vault key. Do
                    // not claim that overwriting its logical blocks erases flash.
                    if (file.extension == "data") overwrite(file) { progress(minOf(it, size)) }
                    else overwrite(file) {}
                }
                check(!file.exists() || file.delete())
                check(!file.exists())
            }
            check(!VaultItemKeys.exists(id))
            check(marker.delete() && !marker.exists())
            progress(size)
            return true
        } catch (_: Exception) {
            // A durable marker survives failure or process death. Only a verified
            // completion unblocks the id. A subsequent unlock retries cleanup.
            return false
        } finally { synchronized(state) { deleting.remove(id) } }
    }

    /** Legacy fallback. Verify the entire logical overwrite, including the final partial block. */
    private fun overwrite(file: File, progress: (Long) -> Unit) {
        RandomAccessFile(file, "rw").use { f ->
            val length = f.length()
            val zero = ByteArray(minOf(BLOCK.toLong(), length).toInt())
            var pos = 0L
            while (pos < length) {
                val n = minOf(zero.size.toLong(), length - pos).toInt()
                f.write(zero, 0, n)
                pos += n
                progress(pos)
            }
            f.fd.sync()
            check(f.length() == length)
            f.seek(0)
            var left = length
            while (left > 0) {
                val n = minOf(zero.size.toLong(), left).toInt()
                f.readFully(zero, 0, n)
                for (i in 0 until n) check(zero[i].toInt() == 0)
                left -= n
            }
        }
    }

    fun setFolder(ctx: Context, item: Item, folder: String): Boolean {
        val epoch = Keyring.epoch
        val k = try { Keyring.key() } catch (_: Exception) { return false }
        return try {
            synchronized(state) {
                if (!available(ctx, item.id) || Keyring.epoch != epoch) return false
                details(ctx, item.id, k).use { d ->
                    if (folder.isBlank()) d.fields.remove("folder") else d.fields.put("folder", folder.trim())
                    val record = d.encode(item.id)
                    try {
                        val sealed = Crypto.gcmEncrypt(record, k, "${item.id}/meta")
                        check(Keyring.epoch == epoch)
                        Crypto.atomicWrite(File(root(ctx), "${item.id}.meta"), sealed)
                    } finally { record.fill(0) }
                }
                true
            }
        } catch (_: Exception) { false } finally { k.fill(0) }
    }

    fun folders(items: List<Item>): List<String> = items.map { it.folder }.filter { it.isNotBlank() }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)

    /** AppLock handles recovery after any failure. Sweep orphaned aliases as well as known records. */
    fun wipe(ctx: Context) {
        synchronized(state) {
            check(!wiping && writing.isEmpty() && deleting.isEmpty()) { "A vault operation is still active" }
            wiping = true
        }
        try {
            ExpiringShareProvider.revoke(ctx)
            closeReaders()
            uk.jj.swarm.ui.Pictures.wipe()
            VaultItemKeys.destroyAll()
            val dir = root(ctx)
            checkNotNull(dir.listFiles()).forEach { f -> check(f.isFile && f.delete()) }
            check(checkNotNull(dir.listFiles()).isEmpty())
        } finally { synchronized(state) { wiping = false } }
    }

    fun reader(ctx: Context, item: Item): Reader {
        val epoch = Keyring.epoch
        val master = Keyring.key()
        MemoryCare.vaultUsed()
        try {
            synchronized(state) {
                check(available(ctx, item.id))
                details(ctx, item.id, master).use { d ->
                    check(d.fields.getLong("size") == item.size)
                    val k = (d.contentKey ?: master).clone()
                    try {
                        val r = Reader(File(root(ctx), "${item.id}.data"), item.id, k, epoch)
                        readers.add(r)
                        if (Keyring.epoch != epoch || !Keyring.unlocked || SecurePrefs.inErasure) {
                            r.close()
                            throw IOException("Swarm Pro locked")
                        }
                        return r
                    } catch (e: Exception) { k.fill(0); throw e }
                }
            }
        } finally { master.fill(0) }
    }

    internal fun closeReaders(id: String? = null) {
        readers.filter { id == null || it.itemId == id }.forEach { it.close() }
    }

    /** Deletion and locking end open reads and clear both keys and cached plaintext blocks. */
    class Reader(file: File, internal val itemId: String, private val key: ByteArray, private val epoch: Long, private val stopOnLock: Boolean = true) : AutoCloseable {
        private val raf = RandomAccessFile(file, "r")
        private var cached = -1L
        private var clear = ByteArray(0)
        private var closed = false
        @Synchronized fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
            if (closed || stopOnLock && Keyring.epoch != epoch) throw IOException("Vault closed")
            require(pos >= 0 && off >= 0 && len >= 0 && off <= buf.size - len)
            if (len == 0) return 0
            val block = pos / BLOCK
            if (block != cached) load(block)
            if (stopOnLock && Keyring.epoch != epoch) throw IOException("Vault closed")
            val at = (pos % BLOCK).toInt()
            if (at >= clear.size) return -1
            val n = minOf(len, clear.size - at)
            System.arraycopy(clear, at, buf, off, n)
            return n
        }
        private fun load(block: Long) {
            raf.seek(Math.multiplyExact(block, REC.toLong()))
            val n = raf.readInt()
            if (n !in 0..BLOCK) throw IOException("This sealed file is damaged")
            val enc = ByteArray(n + 28)
            raf.readFully(enc)
            clear.fill(0)
            cached = -1L
            clear = Crypto.gcmDecrypt(enc, key, bodyAad(itemId, block, n))
            cached = block
        }
        @Synchronized override fun close() {
            if (closed) return
            closed = true
            clear.fill(0)
            key.fill(0)
            readers.remove(this)
            try { raf.close() } catch (_: Exception) {}
        }
    }
}
