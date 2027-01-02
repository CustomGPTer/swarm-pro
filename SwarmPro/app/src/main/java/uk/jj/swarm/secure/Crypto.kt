// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Seals small secrets with a key that cannot leave this phone, so copied files are useless anywhere else. */
interface DeviceSeal {
    fun seal(data: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
    /** 1.4: seals with [context] bound in, so a sealed record can't be relabelled as an older, laxer kind. */
    fun sealBound(data: ByteArray, context: String): ByteArray = seal(data)
    fun openBound(sealed: ByteArray, context: String): ByteArray = open(sealed)
}

/**
 * An Android Keystore key, held in the phone's StrongBox security chip where it has one and otherwise in its
 * trusted execution environment. It can't be exported and needs no fingerprint or PIN, so Swarm Pro can keep
 * downloading while locked. It is lost only with Swarm Pro's data or a factory reset. (As in Torus File Manager.)
 */
class ChipSeal(private val alias: String, private val unlockedAlias: String? = null) : DeviceSeal {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    @Volatile private var unlockedUsable: Boolean? = null
    /** A usable Keystore entry alone does not prove that it resides in secure hardware. */
    @Suppress("DEPRECATION")
    fun hardwareBacked(useUnlocked: Boolean = false): Boolean = try {
        val name = if (useUnlocked) checkNotNull(unlockedAlias) else alias
        val k = store().getKey(name, null) as SecretKey
        val info = javax.crypto.SecretKeyFactory.getInstance(k.algorithm, "AndroidKeyStore")
            .getKeySpec(k, android.security.keystore.KeyInfo::class.java) as android.security.keystore.KeyInfo
        if (Build.VERSION.SDK_INT >= 31) {
            info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
        } else info.isInsideSecureHardware
    } catch (_: Exception) { false }

    private fun generate(name: String, unlockedOnly: Boolean): SecretKey {
        fun spec(strongBox: Boolean) = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256)
            .setRandomizedEncryptionRequired(true).setIsStrongBoxBacked(strongBox).apply { if (unlockedOnly) setUnlockedDeviceRequired(true) }.build()
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        return try { g.init(spec(true)); g.generateKey() } catch (_: StrongBoxUnavailableException) { g.init(spec(false)); g.generateKey() }
    }
    private fun key(create: Boolean): SecretKey {
        (store().getKey(alias, null) as? SecretKey)?.let { return it }
        check(create) { "The security chip's key for Swarm Pro is not available" }
        return generate(alias, false)
    }
    /**
     * 1.4: on Android 15 and later the app lock's record is sealed by a key that also works only while the phone is
     * unlocked. Earlier Android versions can't make or use such a key without a screen lock and delete it when the
     * screen lock is removed, so they keep the ordinary key. The key is made and tried once before it is relied on.
     * The data key ([DataKey]) never uses this, so downloads carry on while the phone is locked.
     */
    private fun unlockedKey(create: Boolean): SecretKey? {
        val name = unlockedAlias ?: return null
        if (Build.VERSION.SDK_INT < 35) return null
        (store().getKey(name, null) as? SecretKey)?.let { return it }
        if (!create || unlockedUsable == false) return null
        return try {
            val k = generate(name, true); val probe = ByteArray(16) { it.toByte() }
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, k) }; val sealed = c.doFinal(probe)
            val back = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, c.iv)) }.doFinal(sealed)
            check(back.contentEquals(probe)); unlockedUsable = true; k
        } catch (e: Exception) { unlockedUsable = false; try { store().deleteEntry(name) } catch (_: Exception) { }; null }
    }
    /** Layout: key number (1 or 2), nonce (12), ciphertext and tag. The context and key number are authenticated. */
    override fun sealBound(data: ByteArray, context: String): ByteArray {
        val strict = unlockedKey(true); val id: Byte = if (strict != null) 2 else 1
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, strict ?: key(true)); updateAAD(context.toByteArray(Charsets.UTF_8) + id) }
        val iv = c.iv; require(iv.size == 12); return byteArrayOf(id) + iv + c.doFinal(data)
    }
    override fun openBound(sealed: ByteArray, context: String): ByteArray {
        require(sealed.size > 29) { "Sealed record is damaged" }
        val id = sealed[0]
        val k = when (id.toInt()) { 1 -> key(false); 2 -> unlockedKey(false) ?: error("The security chip's key for Swarm Pro is not available"); else -> error("Sealed record is damaged") }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, sealed.copyOfRange(1, 13))); updateAAD(context.toByteArray(Charsets.UTF_8) + id) }
        return c.doFinal(sealed.copyOfRange(13, sealed.size))
    }
    override fun seal(data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(true)) }
        val iv = c.iv; require(iv.size == 12); return iv + c.doFinal(data)
    }
    override fun open(sealed: ByteArray): ByteArray {
        require(sealed.size > 28) { "Sealed record is damaged" }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, sealed.copyOfRange(0, 12))) }
        return c.doFinal(sealed.copyOfRange(12, sealed.size))
    }
    fun delete() { try { store().deleteEntry(alias) } catch (_: Exception) { }; if (unlockedAlias != null) try { store().deleteEntry(unlockedAlias) } catch (_: Exception) { } }
}

/** Only for the PC test run, where there is no Keystore: a key kept in a file beside the data. Never used on a phone. */
class TestSeal(private val file: File) : DeviceSeal {
    private fun key(): ByteArray { if (!file.isFile) { file.parentFile?.mkdirs(); file.writeBytes(Crypto.random(32)) }; return file.readBytes() }
    override fun seal(data: ByteArray): ByteArray { check(!Crypto.testChipBroken) { "chip unavailable" }; return Crypto.gcmEncrypt(data, key(), "test-seal") }
    override fun open(sealed: ByteArray): ByteArray = Crypto.gcmDecrypt(sealed, key(), "test-seal")
    override fun sealBound(data: ByteArray, context: String): ByteArray { check(!Crypto.testChipBroken) { "chip unavailable" }; return byteArrayOf(1) + Crypto.gcmEncrypt(data, key(), "test-seal:$context") }
    override fun openBound(sealed: ByteArray, context: String): ByteArray = Crypto.gcmDecrypt(sealed.copyOfRange(1, sealed.size), key(), "test-seal:$context")
}

object Crypto {
    private val rnd = SecureRandom()
    fun random(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }

    /** True in the PC test run (Robolectric). */
    val testRun: Boolean get() = Build.FINGERPRINT == "robolectric"

    fun seal(ctx: Context, alias: String, unlockedAlias: String? = null): DeviceSeal = if (testRun) TestSeal(File(ctx.filesDir, "secure/test-$alias.key")) else ChipSeal(alias, unlockedAlias)

    /** Deletes every sealing key whose name starts with [prefix], apart from [keep], and checks that they have gone. */
    fun deleteSeals(ctx: Context, prefix: String, keep: String) {
        fun old(names: List<String>) = names.filter { it.startsWith(prefix) && it != keep }
        if (testRun) {
            val dir = File(ctx.filesDir, "secure")
            fun names() = dir.list().orEmpty().filter { it.startsWith("test-") && it.endsWith(".key") }.map { it.removePrefix("test-").removeSuffix(".key") }
            for (n in old(names())) File(dir, "test-$n.key").delete()
            check(old(names()).isEmpty())
        } else {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            for (n in old(store.aliases().toList())) store.deleteEntry(n)
            check(old(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.aliases().toList()).isEmpty()) { "An old key could not be removed" }
        }
    }

    /** PC tests only: makes the next seals fail, to stand in for a phone whose security chip can't be used. */
    @Volatile var testChipBroken = false

    /** AES-256-GCM: iv (12) + ciphertext + tag (16). The [aad] binds the data to what it is, so records can't be swapped. */
    fun gcmEncrypt(data: ByteArray, key: ByteArray, aad: String): ByteArray {
        val iv = random(12)
        // 1.9.9: the cipher's own copies of the key are wiped too.
        return WipeableKey(key).use { k ->
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, iv)); updateAAD(aad.toByteArray(Charsets.UTF_8)) }
            iv + c.doFinal(data)
        }
    }
    fun gcmDecrypt(data: ByteArray, key: ByteArray, aad: String): ByteArray {
        require(data.size >= 28) { "Encrypted record is damaged" }
        return WipeableKey(key).use { k ->
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, data.copyOfRange(0, 12))); updateAAD(aad.toByteArray(Charsets.UTF_8)) }
            c.doFinal(data.copyOfRange(12, data.size))
        }
    }

    /** Writes a file whole or not at all: to a side file first, synced, then moved into place. */
    fun atomicWrite(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val part = File(file.parentFile, ".${file.name}-${UUID.randomUUID()}.part")
        try {
            FileOutputStream(part).use { it.write(bytes); it.fd.sync() }
            Files.move(part.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { part.delete() }
    }
}

/**
 * The key that encrypts Swarm Pro's history and settings on the phone: the torrent list, search and play history,
 * saved searches, feeds, search sites, the downloaded-before list, each torrent's resume files, and settings.
 * It is a random key sealed by the security chip, so Swarm Pro can read it while locked (downloads carry on),
 * but a copy of the files taken off the phone can't be read.
 *
 * 1.9.7: Erase all private data replaces it ([replace]), and the chip's key that sealed it, so nothing written before
 * the erase can be opened again. While that is happening secure/data.key holds both keys, new one first. If it is
 * interrupted at any point every file can still be opened, and the erase finishes the next time Swarm Pro starts.
 */
object DataKey {
    /** One key, sealed by the chip's first key for this, as written by every version up to 1.9.6 and by new installs. */
    private val MAGIC = "SWPDK001".toByteArray(Charsets.US_ASCII)
    private val PLAIN = "SWPDK000".toByteArray(Charsets.US_ASCII)
    /** One or two keys, each with the name of the chip's key that sealed it. */
    private val NAMED = "SWPDK002".toByteArray(Charsets.US_ASCII)
    private const val PREFIX = "swarmpro-data-"
    private const val FIRST = PREFIX + "v1"
    private class Entry(val alias: String, val sealed: ByteArray)

    private var owner: Context? = null
    @Volatile private var key: ByteArray? = null
    private var previous: ByteArray? = null        // only while [replace] is under way
    @Volatile var chipBacked = false; private set

    private fun file(app: Context) = File(app.filesDir, "secure/data.key")
    private fun starts(b: ByteArray, magic: ByteArray) = b.size > 8 && b.copyOfRange(0, 8).contentEquals(magic)

    private fun entries(b: ByteArray): List<Entry> = when {
        starts(b, MAGIC) -> listOf(Entry(FIRST, b.copyOfRange(8, b.size)))
        starts(b, NAMED) -> DataInputStream(b.inputStream(8, b.size - 8)).use { i ->
            val n = i.readUnsignedByte(); check(n in 1..2) { "Data key unreadable" }
            val all = List(n) {
                val alias = i.readUTF(); check(alias.matches(Regex("$PREFIX[0-9a-z]{2,40}"))) { "Data key unreadable" }
                Entry(alias, ByteArray(i.readUnsignedShort()).also { i.readFully(it) })
            }
            check(i.read() < 0) { "Data key unreadable" }
            all
        }
        else -> error("Data key unreadable")
    }
    private fun pack(all: List<Entry>): ByteArray = ByteArrayOutputStream().also { out ->
        out.write(NAMED)
        DataOutputStream(out).use { o -> o.writeByte(all.size); for (e in all) { o.writeUTF(e.alias); o.writeShort(e.sealed.size); o.write(e.sealed) } }
    }.toByteArray()

    /** Seals [k] with the chip's key named [alias] and opens it again before it is relied on. */
    private fun sealed(app: Context, alias: String, k: ByteArray): Entry {
        val seal = Crypto.seal(app, alias)
        val e = Entry(alias, seal.seal(k))
        val checkKey = seal.open(e.sealed)
        try { check(checkKey.contentEquals(k)) } finally { checkKey.fill(0) }
        return e
    }
    private fun hardware(app: Context, alias: String) = (Crypto.seal(app, alias) as? ChipSeal)?.hardwareBacked() ?: Crypto.testRun

    @Synchronized fun get(ctx: Context): ByteArray {
        val app = ctx.applicationContext
        if (owner === app) key?.let { return it }
        // Re-open the key for a new application. Never encrypt a different store with the
        // cached key, or discard a key still in use by a previous store's background writer.
        val f = file(app)
        val prior = if (f.exists()) f.readBytes() else null
        var alias = FIRST
        var before: ByteArray? = null
        val k = when {
            prior == null -> {
                val dir = f.parentFile!!
                check(!File(dir, "swarm.settings").exists() && !File(dir, "private.dat").exists() &&
                    !File(dir, "swarm.initialised").exists()) { "Data key missing" }
                Crypto.random(32)
            }
            // Migrate a legacy unsealed key only once a verified replacement is available.
            prior.size == 40 && starts(prior, PLAIN) -> prior.copyOfRange(8, 40)
            else -> {
                val all = entries(prior)
                alias = all[0].alias
                before = all.getOrNull(1)?.let { Crypto.seal(app, it.alias).open(it.sealed) }
                Crypto.seal(app, alias).open(all[0].sealed)
            }
        }
        try {
            check(k.size == 32 && (before == null || before.size == 32))
            if (prior == null || starts(prior, PLAIN)) Crypto.atomicWrite(f, MAGIC + sealed(app, FIRST, k).sealed)
            chipBacked = hardware(app, alias)
            owner = app
            previous = before
            key = k
            return k
        } catch (e: Exception) {
            k.fill(0); before?.fill(0)
            throw e
        } finally { prior?.fill(0) }
    }

    /** Opens something encrypted with the data key. While the key is being replaced it may still be under the old one. */
    fun open(ctx: Context, data: ByteArray, aad: String): ByteArray {
        val (now, before) = synchronized(this) { get(ctx) to previous }
        return try { Crypto.gcmDecrypt(data, now, aad) } catch (e: Exception) { if (before == null) throw e; Crypto.gcmDecrypt(data, before, aad) }
    }

    /** True when [data] opens with the key in use now, without the one it replaced. */
    fun current(ctx: Context, data: ByteArray, aad: String): Boolean = try { Crypto.gcmDecrypt(data, get(ctx), aad).fill(0); true } catch (_: Exception) { false }

    /**
     * 1.9.7: a new key, sealed by a new key in the chip. Called at the end of an erase, when what is left holds nothing
     * private. [rewrite] must write every file the data key still protects again, and throw if it can't: the old key is
     * then kept, and calling this again carries on. The old key and every older chip key are deleted last, and checked.
     */
    fun replace(ctx: Context, rewrite: () -> Unit) {
        val app = ctx.applicationContext
        val f = file(app)
        synchronized(this) {
            val old = get(app)
            if (previous == null) {
                val fresh = Crypto.random(32)
                val next = sealed(app, PREFIX + Crypto.random(8).joinToString("") { "%02x".format(it) }, fresh)
                Crypto.atomicWrite(f, pack(listOf(next, entries(f.readBytes())[0])))
                previous = old
                key = fresh
            }
        }
        // Not under this object's lock: each store has its own, and asks for the key while holding it.
        rewrite()
        synchronized(this) {
            val now = entries(f.readBytes())[0]
            Crypto.atomicWrite(f, pack(listOf(now)))
            // Not zeroed: another thread could still be holding it, and must never encrypt with a blank key.
            previous = null
            Crypto.deleteSeals(app, PREFIX, now.alias)
            chipBacked = hardware(app, now.alias)
        }
    }

    /** Forgets the key in memory (tests). */
    @Synchronized fun reset() { key?.fill(0); key = null; previous?.fill(0); previous = null; owner = null; chipBacked = false }
}

/**
 * Files Swarm Pro keeps about torrents (resume data, .torrent and magnet copies, the downloaded-before list) are
 * stored encrypted with [DataKey]. Files written by 1.1.3 and earlier are plain; they are still read, and are
 * encrypted the next time they are saved (and once at start, by [SecureFiles.upgrade]).
 */
object SecureFiles {
    private val MAGIC = "SWPF".toByteArray(Charsets.US_ASCII)
    private fun aad(f: File) = "swarmpro-file-v1:" + f.name

    fun isEncrypted(f: File): Boolean = try {
        f.isFile && f.length() >= 32 && f.inputStream().use { val b = ByteArray(4); it.read(b) == 4 && b.contentEquals(MAGIC) }
    } catch (e: Exception) { false }

    fun write(ctx: Context, f: File, bytes: ByteArray) = Crypto.atomicWrite(f, MAGIC + Crypto.gcmEncrypt(bytes, DataKey.get(ctx), aad(f)))
    fun writeText(ctx: Context, f: File, text: String) = write(ctx, f, text.toByteArray(Charsets.UTF_8))

    fun read(ctx: Context, f: File): ByteArray {
        val b = f.readBytes()
        return if (b.size >= 32 && b.copyOfRange(0, 4).contentEquals(MAGIC)) DataKey.open(ctx, b.copyOfRange(4, b.size), aad(f)) else b
    }
    fun readText(ctx: Context, f: File): String = String(read(ctx, f), Charsets.UTF_8)

    /** 1.9.7: writes [f] again under the key in use now. A file that no key opens was already damaged, and is left as it is. */
    fun renew(ctx: Context, f: File) {
        if (!isEncrypted(f)) return
        val clear = try { read(ctx, f) } catch (_: Exception) { return }
        try { write(ctx, f, clear) } finally { clear.fill(0) }
        val b = f.readBytes()
        check(DataKey.current(ctx, b.copyOfRange(4, b.size), aad(f)))
    }

    /** Encrypts any plain file left by an older version. Returns how many were done. */
    fun upgrade(ctx: Context, files: List<File>): Int {
        var n = 0
        for (f in files) if (f.isFile && !isEncrypted(f)) try { write(ctx, f, f.readBytes()); n++ } catch (e: Exception) { }
        return n
    }
}
