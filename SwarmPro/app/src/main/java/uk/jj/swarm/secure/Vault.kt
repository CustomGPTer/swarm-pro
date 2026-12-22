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
import java.io.DataInputStream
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
 *  - A random 256-bit vault key encrypts everything in the vault.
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
    }

    /** A copy of the vault key for one job; the caller wipes it. Throws when locked. */
    @Synchronized fun key(): ByteArray = master?.clone() ?: throw IllegalStateException("Swarm Pro is locked")

    /** Removes the PIN record and the fingerprint keys (app lock turned off, or erased). */
    fun destroy() {
        lockNow()
        synchronized(this) {
            idFile().delete()
            BioKey.disable(app); PresenceKey.delete()
            if (!Crypto.testRun) (seal() as? ChipSeal)?.delete()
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
 * The vault: files sealed inside Swarm Pro, encrypted with the vault key. Each file is two records in Swarm Pro's
 * own storage: "<id>.data" (the file, encrypted in 1 MB blocks so the player can jump to any point) and "<id>.meta"
 * (its name, size and where it came from, also encrypted). Same layout as Torus File Manager's vault.
 */
object Vault {
    const val BLOCK = 1024 * 1024
    private const val REC = 4 + BLOCK + 28
    /**
     * UI records carry no file key. A reader resolves its own key for a single operation.
     * 1.6: [folder] is the vault folder it is sorted into ("" for none); [hash] and [index] say which torrent file it
     * was (set for files sealed from 1.6 on; older ones only know the torrent's name, in [torrent]).
     */
    class Item(val id: String, val name: String, val size: Long, val added: Long, val torrent: String, val autoSealed: Boolean = false,
               val folder: String = "", val hash: String = "", val index: Int = -1)

    fun root(ctx: Context) = File(ctx.applicationContext.filesDir, "vault").apply { mkdirs() }
    /** Sealed files, including ones sealed while locked that are waiting for the next unlock to be listed. */
    fun count(ctx: Context): Int = root(ctx).listFiles { f -> f.name.endsWith(".meta") || f.name.endsWith(".box") }?.size ?: 0
    /** How many were sealed while Swarm Pro was locked and will appear at the next unlock. */
    fun waiting(ctx: Context): Int = root(ctx).listFiles { f -> f.name.endsWith(".box") }?.size ?: 0

    private fun bodyAad(id: String, block: Long, n: Int) = "$id/body/$block/$n"

    fun list(ctx: Context): List<Item> {
        val k = Keyring.key()
        try {
            return root(ctx).listFiles { f -> f.name.endsWith(".meta") }.orEmpty().mapNotNull { m ->
                val id = m.name.removeSuffix(".meta")
                try {
                    val clear = Crypto.gcmDecrypt(m.readBytes(), k, "$id/meta")
                    val o = try { JSONObject(String(clear, Charsets.UTF_8)) } finally { clear.fill(0) }
                    val boxed = o.remove("fk") != null
                    if (File(root(ctx), "$id.data").isFile) Item(id, o.getString("name"), o.getLong("size"), o.optLong("added"), o.optString("torrent"), boxed,
                        o.optString("folder"), o.optString("hash"), o.optInt("index", -1)) else null
                } catch (e: Exception) { null }
            }.sortedByDescending { it.added }
        } finally { k.fill(0) }
    }

    /**
     * Seals [src] into the vault. Every block is read back and checked against the original before this returns,
     * so the original can then be deleted safely. [progress] gets the bytes done so far.
     */
    fun add(ctx: Context, src: File, torrent: String = "", progress: (Long) -> Unit = {}, hash: String = "", index: Int = -1): Item {
        require(src.isFile) { "That file isn't there" }
        val k = Keyring.key()
        val id = UUID.randomUUID().toString()
        val dir = root(ctx)
        val body = File(dir, "$id.data"); val meta = File(dir, "$id.meta"); val part = File(dir, "$id.partial")
        var ok = false
        try {
            val want = MessageDigest.getInstance("SHA-256")
            var total = 0L
            DataOutputStream(part.outputStream().buffered(1 shl 20)).use { out ->
                src.inputStream().buffered(1 shl 20).use { input ->
                    val buf = ByteArray(BLOCK); var block = 0L
                    try {
                        while (true) {
                            var n = 0
                            while (n < BLOCK) { val r = input.read(buf, n, BLOCK - n); if (r < 0) break; n += r }
                            out.writeInt(n)
                            val chunk = buf.copyOf(n)
                            want.update(chunk)
                            out.write(Crypto.gcmEncrypt(chunk, k, bodyAad(id, block, n))); chunk.fill(0)
                            total += n; block++; progress(total)
                            if (n == 0) break
                        }
                    } finally { buf.fill(0) }
                }
            }
            require(total == src.length()) { "The file changed while it was being sealed" }
            // Read the sealed copy back and check it matches before anything else happens.
            val got = MessageDigest.getInstance("SHA-256")
            reader(part, id, k.clone()).use { r -> val b = ByteArray(1 shl 16); var pos = 0L; while (pos < total) { val n = r.read(pos, b, 0, b.size); if (n <= 0) break; got.update(b, 0, n); pos += n } }
            require(MessageDigest.isEqual(want.digest(), got.digest())) { "The sealed copy didn't match. The original is untouched." }
            val o = JSONObject().put("name", src.name).put("size", total).put("added", System.currentTimeMillis()).put("torrent", torrent)
            if (hash.isNotEmpty()) o.put("hash", hash).put("index", index)
            Crypto.atomicWrite(meta, Crypto.gcmEncrypt(o.toString().toByteArray(Charsets.UTF_8), k, "$id/meta"))
            if (!part.renameTo(body)) throw IOException("Could not finish sealing")
            ok = true
            return Item(id, src.name, total, o.getLong("added"), torrent, false, "", hash, index)
        } finally {
            part.delete()
            if (!ok) { body.delete(); meta.delete() }
            k.fill(0)
        }
    }

    /**
     * 1.4: seals [src] without needing the vault key, so a download can be sealed while Swarm Pro is locked.
     * The file gets its own random key; that key and the file's details are locked into "<id>.box" with the vault's
     * public key ([SealBox]), which only the vault key can open. At the next unlock [adopt] turns each box into an
     * ordinary vault record. As with [add], the sealed copy is read back and checked before this returns.
     */
    fun addBoxed(ctx: Context, src: File, torrent: String = "", progress: (Long) -> Unit = {}, hash: String = "", index: Int = -1, id: String = UUID.randomUUID().toString()): String {
        require(src.isFile) { "That file isn't there" }
        val pub = SealBox.publicKey(ctx) ?: throw IOException("The vault isn't ready to seal files yet. Unlock Swarm Pro once.")
        val k = Crypto.random(32)
        require(UUID.fromString(id).toString() == id)
        val dir = root(ctx)
        val body = File(dir, "$id.data"); val box = File(dir, "$id.box"); val part = File(dir, "$id.partial")
        var ok = false
        try {
            val want = MessageDigest.getInstance("SHA-256")
            var total = 0L
            DataOutputStream(part.outputStream().buffered(1 shl 20)).use { out ->
                src.inputStream().buffered(1 shl 20).use { input ->
                    val buf = ByteArray(BLOCK); var block = 0L
                    try {
                        while (true) {
                            var n = 0
                            while (n < BLOCK) { val r = input.read(buf, n, BLOCK - n); if (r < 0) break; n += r }
                            out.writeInt(n)
                            val chunk = buf.copyOf(n)
                            want.update(chunk)
                            out.write(Crypto.gcmEncrypt(chunk, k, bodyAad(id, block, n))); chunk.fill(0)
                            total += n; block++; progress(total)
                            if (n == 0) break
                        }
                    } finally { buf.fill(0) }
                }
            }
            require(total == src.length()) { "The file changed while it was being sealed" }
            val got = MessageDigest.getInstance("SHA-256")
            Reader(part, id, k.clone(), Keyring.epoch, false).use { r -> val b = ByteArray(1 shl 16); var pos = 0L; while (pos < total) { val n = r.read(pos, b, 0, b.size); if (n <= 0) break; got.update(b, 0, n); pos += n } }
            require(MessageDigest.isEqual(want.digest(), got.digest())) { "The sealed copy didn't match. The original is untouched." }
            val o = JSONObject().put("name", src.name).put("size", total).put("added", System.currentTimeMillis()).put("torrent", torrent)
            if (hash.isNotEmpty()) o.put("hash", hash).put("index", index)
            o.put("fk", android.util.Base64.encodeToString(k, android.util.Base64.NO_WRAP))
            Crypto.atomicWrite(box, SealBox.seal(pub, o.toString().toByteArray(Charsets.UTF_8), id))
            if (!part.renameTo(body)) throw IOException("Could not finish sealing")
            ok = true
            return id
        } finally {
            part.delete()
            if (!ok) { body.delete(); box.delete() }
            k.fill(0)
        }
    }

    /** Turns files sealed while locked into ordinary vault records. Needs Swarm Pro unlocked. Returns how many. */
    fun adopt(ctx: Context): Int {
        val boxes = root(ctx).listFiles { f -> f.name.endsWith(".box") }.orEmpty()
        if (boxes.isEmpty()) return 0
        val k = Keyring.key()
        var n = 0
        try {
            for (b in boxes) try {
                val id = b.name.removeSuffix(".box")
                if (!File(root(ctx), "$id.data").isFile) { b.delete(); continue }
                val clear = SealBox.open(ctx, k, b.readBytes(), id)
                JSONObject(String(clear, Charsets.UTF_8)).getString("name")       // must parse before it replaces the box
                Crypto.atomicWrite(File(root(ctx), "$id.meta"), Crypto.gcmEncrypt(clear, k, "$id/meta"))
                clear.fill(0); b.delete(); n++
            } catch (e: Exception) { android.util.Log.w("SwarmPro", "vault box", e) }
        } finally { k.fill(0) }
        return n
    }

    /** Puts a normal copy of [item] in [dir], under a free name. Returns the new file. */
    fun export(ctx: Context, item: Item, dir: File, progress: (Long) -> Unit = {}): File {
        dir.mkdirs()
        val out = uk.jj.swarm.Store.freeName(dir, item.name)
        val part = File(dir, ".${out.name}.swarm-part")
        try {
            reader(ctx, item).use { r ->
                part.outputStream().buffered(1 shl 20).use { o ->
                    val b = ByteArray(1 shl 20); var pos = 0L
                    while (pos < item.size) { val n = r.read(pos, b, 0, b.size); if (n <= 0) break; o.write(b, 0, n); pos += n; progress(pos) }
                    b.fill(0)
                }
            }
            require(part.length() == item.size) { "The copy came out the wrong size" }
            if (!part.renameTo(out)) throw IOException("Could not save the copy")
            return out
        } finally { part.delete() }
    }

    /**
     * Deletes an item from the vault. 1.6: the record is overwritten before it is deleted. Its details (and, for a file
     * sealed by itself, its own key) are overwritten with random bytes, and with [wipeBody] the encrypted file itself
     * is overwritten with zeros, so nothing of it can be read back from the phone's storage afterwards.
     * [progress] gets the bytes overwritten so far.
     */
    fun remove(ctx: Context, item: Item, wipeBody: Boolean = false, progress: (Long) -> Unit = {}): Boolean {
        val d = File(root(ctx), "${item.id}.data"); val m = File(root(ctx), "${item.id}.meta"); val b = File(root(ctx), "${item.id}.box")
        for (f in listOf(m, b)) overwrite(f, true) {}
        if (wipeBody) overwrite(d, false, progress)
        d.delete(); m.delete(); b.delete()
        return !d.exists() && !m.exists() && !b.exists()
    }

    /** Writes over [f] in place (random bytes, or zeros for big files), then flushes it to storage. */
    private fun overwrite(f: File, random: Boolean, progress: (Long) -> Unit) {
        if (!f.isFile) return
        try {
            java.io.RandomAccessFile(f, "rw").use { raf ->
                val len = raf.length(); val buf = ByteArray(1 shl 20); var pos = 0L
                while (pos < len) {
                    val n = minOf(buf.size.toLong(), len - pos).toInt()
                    if (random) java.security.SecureRandom().nextBytes(buf)
                    raf.write(buf, 0, n); pos += n; progress(pos)
                }
                raf.fd.sync()
            }
        } catch (e: Exception) { }
    }

    /**
     * 1.6: puts [item] in vault folder [folder] ("" takes it out of any folder). Only its encrypted details change;
     * the file itself is not touched. Returns false if it couldn't be done.
     */
    fun setFolder(ctx: Context, item: Item, folder: String): Boolean {
        val m = File(root(ctx), "${item.id}.meta")
        if (!m.isFile) return false
        val k = Keyring.key()
        return try {
            val clear = Crypto.gcmDecrypt(m.readBytes(), k, "${item.id}/meta")
            val o = JSONObject(String(clear, Charsets.UTF_8)); clear.fill(0)
            if (folder.isBlank()) o.remove("folder") else o.put("folder", folder.trim())
            Crypto.atomicWrite(m, Crypto.gcmEncrypt(o.toString().toByteArray(Charsets.UTF_8), k, "${item.id}/meta"))
            true
        } catch (e: Exception) { false } finally { k.fill(0) }
    }

    /** 1.6: the vault's folders, in name order. A folder exists while something is in it. */
    fun folders(items: List<Item>): List<String> = items.map { it.folder }.filter { it.isNotBlank() }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)

    /** Everything in the vault goes (after too many wrong PINs, with Erase turned on). */
    fun wipe(ctx: Context) { root(ctx).listFiles()?.forEach { it.delete() } }

    fun reader(ctx: Context, item: Item): Reader {
        val epoch = Keyring.epoch
        val key = Keyring.key()
        val data = File(root(ctx), "${item.id}.data")
        val k = if (!item.autoSealed) key else try {
            val clear = Crypto.gcmDecrypt(File(root(ctx), "${item.id}.meta").readBytes(), key, "${item.id}/meta")
            try {
                val encoded = JSONObject(String(clear, Charsets.UTF_8)).getString("fk")
                android.util.Base64.decode(encoded, android.util.Base64.NO_WRAP)
            } finally { clear.fill(0) }
        } finally { key.fill(0) }
        return try {
            check(Keyring.unlocked && epoch == Keyring.epoch)
            Reader(data, item.id, k, epoch)
        } catch (e: Exception) { k.fill(0); throw e }
    }
    private fun reader(f: File, id: String, key: ByteArray) = Reader(f, id, key, Keyring.epoch)

    /**
     * Reads a sealed file from any point, a block at a time. Stops working as soon as Swarm Pro locks (the vault key
     * changes epoch), so a sealed video can't keep playing behind the lock screen.
     */
    class Reader(file: File, private val id: String, private val key: ByteArray, private val epoch: Long, private val stopOnLock: Boolean = true) : AutoCloseable {
        private val raf = RandomAccessFile(file, "r")
        private var cached = -1L
        private var clear = ByteArray(0)
        fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
            if (stopOnLock && Keyring.epoch != epoch) throw IOException("Swarm Pro locked")
            val block = pos / BLOCK
            if (block != cached) load(block)
            val at = (pos - block * BLOCK).toInt()
            if (at >= clear.size) return -1
            val n = minOf(len, clear.size - at)
            System.arraycopy(clear, at, buf, off, n)
            return n
        }
        private fun load(block: Long) {
            raf.seek(block * REC)
            val n = raf.readInt()
            if (n !in 0..BLOCK) throw IOException("This sealed file is damaged")
            val enc = ByteArray(n + 28); raf.readFully(enc)
            clear.fill(0)
            clear = Crypto.gcmDecrypt(enc, key, bodyAad(id, block, n))
            cached = block
        }
        override fun close() { clear.fill(0); key.fill(0); try { raf.close() } catch (e: Exception) { } }
    }
}
