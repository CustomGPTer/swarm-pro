package uk.jj.swarm.secure

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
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
}

/**
 * An Android Keystore key, held in the phone's StrongBox security chip where it has one and otherwise in its
 * trusted execution environment. It can't be exported and needs no fingerprint or PIN, so Swarm Pro can keep
 * downloading while locked. It is lost only with Swarm Pro's data or a factory reset. (As in Torus File Manager.)
 */
class ChipSeal(private val alias: String) : DeviceSeal {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key(create: Boolean): SecretKey {
        (store().getKey(alias, null) as? SecretKey)?.let { return it }
        check(create) { "The security chip's key for Swarm Pro is not available" }
        fun spec(strongBox: Boolean) = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256)
            .setRandomizedEncryptionRequired(true).setIsStrongBoxBacked(strongBox).build()
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        return try { g.init(spec(true)); g.generateKey() } catch (_: StrongBoxUnavailableException) { g.init(spec(false)); g.generateKey() }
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
    fun delete() { try { store().deleteEntry(alias) } catch (_: Exception) { } }
}

/** Only for the PC test run, where there is no Keystore: a key kept in a file beside the data. Never used on a phone. */
class TestSeal(private val file: File) : DeviceSeal {
    private fun key(): ByteArray { if (!file.isFile) { file.parentFile?.mkdirs(); file.writeBytes(Crypto.random(32)) }; return file.readBytes() }
    override fun seal(data: ByteArray): ByteArray = Crypto.gcmEncrypt(data, key(), "test-seal")
    override fun open(sealed: ByteArray): ByteArray = Crypto.gcmDecrypt(sealed, key(), "test-seal")
}

object Crypto {
    private val rnd = SecureRandom()
    fun random(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }

    /** True in the PC test run (Robolectric). */
    val testRun: Boolean get() = Build.FINGERPRINT == "robolectric"

    fun seal(ctx: Context, alias: String): DeviceSeal = if (testRun) TestSeal(File(ctx.filesDir, "secure/test-$alias.key")) else ChipSeal(alias)

    /** AES-256-GCM: iv (12) + ciphertext + tag (16). The [aad] binds the data to what it is, so records can't be swapped. */
    fun gcmEncrypt(data: ByteArray, key: ByteArray, aad: String): ByteArray {
        val iv = random(12)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)); updateAAD(aad.toByteArray(Charsets.UTF_8)) }
        return iv + c.doFinal(data)
    }
    fun gcmDecrypt(data: ByteArray, key: ByteArray, aad: String): ByteArray {
        require(data.size >= 28) { "Encrypted record is damaged" }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, data.copyOfRange(0, 12))); updateAAD(aad.toByteArray(Charsets.UTF_8)) }
        return c.doFinal(data.copyOfRange(12, data.size))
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
 */
object DataKey {
    private val MAGIC = "SWPDK001".toByteArray(Charsets.US_ASCII)
    private val PLAIN = "SWPDK000".toByteArray(Charsets.US_ASCII)
    @Volatile private var key: ByteArray? = null
    /** False only if the phone's security chip could not be used, so the key is kept unsealed (still encrypted data). */
    @Volatile var chipBacked = true; private set

    @Synchronized fun get(ctx: Context): ByteArray {
        key?.let { return it }
        val f = File(ctx.filesDir, "secure/data.key")
        val seal = Crypto.seal(ctx, "swarmpro-data-v1")
        if (f.isFile) {
            val b = f.readBytes()
            val k = try {
                when {
                    b.size > 8 && b.copyOfRange(0, 8).contentEquals(MAGIC) -> seal.open(b.copyOfRange(8, b.size)).also { chipBacked = true }
                    b.size == 40 && b.copyOfRange(0, 8).contentEquals(PLAIN) -> b.copyOfRange(8, 40).also { chipBacked = false }
                    else -> null
                }
            } catch (e: Exception) { android.util.Log.w("SwarmPro", "data key", e); null }
            if (k != null) { key = k; return k }
            // The chip can no longer open it. Keep it aside (in case the chip comes back) and carry on with a new key,
            // rather than stop Swarm Pro opening; records sealed with the old key are then kept aside as unreadable.
            f.renameTo(File(f.parentFile, "data.key.lost-" + System.currentTimeMillis()))
        }
        val k = Crypto.random(32)
        val stored = try { MAGIC + seal.seal(k) } catch (e: Exception) { chipBacked = false; PLAIN + k }
        Crypto.atomicWrite(f, stored)
        key = k; return k
    }

    /** Forgets the key in memory (tests). */
    @Synchronized fun reset() { key = null }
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
        return if (b.size >= 32 && b.copyOfRange(0, 4).contentEquals(MAGIC)) Crypto.gcmDecrypt(b.copyOfRange(4, b.size), DataKey.get(ctx), aad(f)) else b
    }
    fun readText(ctx: Context, f: File): String = String(read(ctx, f), Charsets.UTF_8)

    /** Encrypts any plain file left by an older version. Returns how many were done. */
    fun upgrade(ctx: Context, files: List<File>): Int {
        var n = 0
        for (f in files) if (f.isFile && !isEncrypted(f)) try { write(ctx, f, f.readBytes()); n++ } catch (e: Exception) { }
        return n
    }
}
