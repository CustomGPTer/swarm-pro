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
 * The vault key is in memory only while Swarm Pro is unlocked, and is wiped when it locks.
 */
object Keyring {
    private val MAGIC = "SWPID001".toByteArray(Charsets.US_ASCII)
    private val SEALED = "SWPIDS01".toByteArray(Charsets.US_ASCII)
    private val PROOF = "Swarm Pro vault v1".toByteArray(Charsets.UTF_8)
    private const val HEADER = 36           // magic 8, salt 16, memory/passes/lanes 12
    val KDF_CHOICES = listOf(Argon2.Params(65536, 3, 1), Argon2.Params(32768, 4, 1))

    @Volatile private var master: ByteArray? = null
    @Volatile var epoch = 0L; private set
    private lateinit var app: Context
    lateinit var guard: Guard; private set
    /** Lighter Argon2id settings for the PC tests only, which make many keys. */
    @Volatile var testKdf: List<Argon2.Params>? = null

    @Synchronized fun init(ctx: Context) {
        if (::app.isInitialized && app === ctx.applicationContext) return
        master?.fill(0); master = null
        app = ctx.applicationContext
        guard = Guard(File(app.filesDir, "secure/guard"), { SystemClock.elapsedRealtime() },
            { try { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1).toLong() } catch (e: Exception) { -1L } })
    }

    private fun idFile() = File(app.filesDir, "secure/identity")
    private fun seal() = Crypto.seal(app, "swarmpro-lock-v1")

    val configured: Boolean get() = idFile().isFile
    val unlocked: Boolean get() = master != null
    /** True when the PIN record is sealed by the security chip (false only if the chip could not be used). */
    val chipBound: Boolean get() = try { idFile().readBytes().copyOfRange(0, 8).contentEquals(SEALED) } catch (e: Exception) { false }

    sealed class Result {
        object Ok : Result()
        class Wrong(val waitMs: Long) : Result()
        class Wait(val waitMs: Long) : Result()
        object Erased : Result()
        object NoMemory : Result()
    }
    class NotEnoughMemory : IOException("Not enough free memory to check the PIN. Close other apps and try again.")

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

    private fun store(portable: ByteArray) {
        val bytes = try { SEALED + seal().seal(portable) } catch (e: Exception) { portable }
        Crypto.atomicWrite(idFile(), bytes)
    }
    private fun portable(): ByteArray {
        val b = idFile().readBytes()
        return if (b.size > 8 && b.copyOfRange(0, 8).contentEquals(SEALED)) seal().open(b.copyOfRange(8, b.size)) else b
    }

    /** Opens the vault key with [pin]; throws on a wrong PIN. Does not touch the wrong-PIN count. */
    private fun open(pin: String): ByteArray {
        val b = portable()
        require(b.size >= HEADER + 60 + 28 && b.copyOfRange(0, 8).contentEquals(MAGIC)) { "The PIN record is damaged" }
        val bb = ByteBuffer.wrap(b, 24, 12)
        val p = Argon2.Params(bb.int, bb.int, bb.int)
        require(p.memoryKb in 8..1_048_576 && p.iterations in 1..10 && p.parallelism in 1..4) { "Unsupported PIN record" }
        val header = b.copyOfRange(0, HEADER)
        val wrap = argon(pin, b.copyOfRange(8, 24), p)
        try {
            val k = Crypto.gcmDecrypt(b.copyOfRange(HEADER, HEADER + 60), wrap, aad(header))
            proof(b, k)
            return k
        } finally { wrap.fill(0) }
    }
    private fun proof(b: ByteArray, k: ByteArray) {
        require(MessageDigest.isEqual(Crypto.gcmDecrypt(b.copyOfRange(HEADER + 60, b.size), k, "swarmpro-identity"), PROOF)) { "Wrong PIN" }
    }

    /** Sets up the lock with a new vault key (turning the app lock on). */
    @Synchronized fun create(pin: String) {
        val k = Crypto.random(32)
        store(build(k, pin))
        guard.succeeded()
        BioKey.disable(app)
        master?.fill(0); master = k; epoch++
    }

    /** Tries a PIN. On success the vault key is in memory until [lockNow]. */
    fun unlock(pin: String, erase: (() -> Unit)? = null): Result {
        val wait = guard.remaining(); if (wait > 0) return Result.Wait(wait)
        val k = try { open(pin) } catch (e: NotEnoughMemory) { return Result.NoMemory } catch (e: Exception) {
            if (guard.failed()) { erase?.invoke(); guard.resetAfterErase(); return Result.Erased }
            return Result.Wrong(guard.remaining())
        }
        guard.succeeded()
        synchronized(this) { master?.fill(0); master = k; epoch++ }
        return Result.Ok
    }

    /** Checks a PIN without unlocking anything new (to confirm it's you). Counts as a try. */
    fun verify(pin: String, erase: (() -> Unit)? = null): Result {
        val wait = guard.remaining(); if (wait > 0) return Result.Wait(wait)
        return try { open(pin).fill(0); guard.succeeded(); Result.Ok } catch (e: NotEnoughMemory) { Result.NoMemory } catch (e: Exception) {
            if (guard.failed()) { erase?.invoke(); guard.resetAfterErase(); Result.Erased } else Result.Wrong(guard.remaining())
        }
    }

    /** A new PIN for the same vault key. Needs Swarm Pro unlocked. */
    @Synchronized fun changePin(pin: String) { val k = master ?: error("Locked"); store(build(k, pin)) }

    /** Unlocks with a vault key released by a fingerprint. */
    @Synchronized fun unlockWith(k: ByteArray): Boolean {
        return try { proof(portable(), k); master?.fill(0); master = k.clone(); epoch++; guard.succeeded(); true } catch (e: Exception) { false } finally { k.fill(0) }
    }

    @Synchronized fun lockNow() { master?.fill(0); master = null; epoch++ }

    /** A copy of the vault key for one job; the caller wipes it. Throws when locked. */
    @Synchronized fun key(): ByteArray = master?.clone() ?: throw IllegalStateException("Swarm Pro is locked")

    /** Removes the PIN record and the fingerprint key (app lock turned off, or erased). */
    @Synchronized fun destroy() {
        lockNow()
        idFile().delete()
        BioKey.disable(app)
        if (!Crypto.testRun) (seal() as? ChipSeal)?.delete()
    }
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
    data class Item(val id: String, val name: String, val size: Long, val added: Long, val torrent: String)

    fun root(ctx: Context) = File(ctx.applicationContext.filesDir, "vault").apply { mkdirs() }
    fun count(ctx: Context): Int = root(ctx).listFiles { f -> f.name.endsWith(".meta") }?.size ?: 0

    private fun bodyAad(id: String, block: Long, n: Int) = "$id/body/$block/$n"

    fun list(ctx: Context): List<Item> {
        val k = Keyring.key()
        try {
            return root(ctx).listFiles { f -> f.name.endsWith(".meta") }.orEmpty().mapNotNull { m ->
                val id = m.name.removeSuffix(".meta")
                try {
                    val o = JSONObject(String(Crypto.gcmDecrypt(m.readBytes(), k, "$id/meta"), Charsets.UTF_8))
                    if (File(root(ctx), "$id.data").isFile) Item(id, o.getString("name"), o.getLong("size"), o.optLong("added"), o.optString("torrent")) else null
                } catch (e: Exception) { null }
            }.sortedByDescending { it.added }
        } finally { k.fill(0) }
    }

    /**
     * Seals [src] into the vault. Every block is read back and checked against the original before this returns,
     * so the original can then be deleted safely. [progress] gets the bytes done so far.
     */
    fun add(ctx: Context, src: File, torrent: String = "", progress: (Long) -> Unit = {}): Item {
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
            Crypto.atomicWrite(meta, Crypto.gcmEncrypt(o.toString().toByteArray(Charsets.UTF_8), k, "$id/meta"))
            if (!part.renameTo(body)) throw IOException("Could not finish sealing")
            ok = true
            return Item(id, src.name, total, o.getLong("added"), torrent)
        } finally {
            part.delete()
            if (!ok) { body.delete(); meta.delete() }
            k.fill(0)
        }
    }

    /** Puts a normal copy of [item] in [dir], under a free name. Returns the new file. */
    fun export(ctx: Context, item: Item, dir: File, progress: (Long) -> Unit = {}): File {
        dir.mkdirs()
        val out = uk.jj.swarm.Store.freeName(dir, item.name)
        val part = File(dir, ".${out.name}.swarm-part")
        val k = Keyring.key()
        try {
            reader(File(root(ctx), "${item.id}.data"), item.id, k.clone()).use { r ->
                part.outputStream().buffered(1 shl 20).use { o ->
                    val b = ByteArray(1 shl 20); var pos = 0L
                    while (pos < item.size) { val n = r.read(pos, b, 0, b.size); if (n <= 0) break; o.write(b, 0, n); pos += n; progress(pos) }
                    b.fill(0)
                }
            }
            require(part.length() == item.size) { "The copy came out the wrong size" }
            if (!part.renameTo(out)) throw IOException("Could not save the copy")
            return out
        } finally { part.delete(); k.fill(0) }
    }

    /** Deletes an item from the vault. */
    fun remove(ctx: Context, item: Item): Boolean {
        val d = File(root(ctx), "${item.id}.data"); val m = File(root(ctx), "${item.id}.meta")
        d.delete(); m.delete()
        return !d.exists() && !m.exists()
    }

    /** Everything in the vault goes (after too many wrong PINs, with Erase turned on). */
    fun wipe(ctx: Context) { root(ctx).listFiles()?.forEach { it.delete() } }

    fun reader(ctx: Context, item: Item): Reader = reader(File(root(ctx), "${item.id}.data"), item.id, Keyring.key())
    private fun reader(f: File, id: String, key: ByteArray) = Reader(f, id, key, Keyring.epoch)

    /**
     * Reads a sealed file from any point, a block at a time. Stops working as soon as Swarm Pro locks (the vault key
     * changes epoch), so a sealed video can't keep playing behind the lock screen.
     */
    class Reader(file: File, private val id: String, private val key: ByteArray, private val epoch: Long) : AutoCloseable {
        private val raf = RandomAccessFile(file, "r")
        private var cached = -1L
        private var clear = ByteArray(0)
        fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int {
            if (Keyring.epoch != epoch) throw IOException("Swarm Pro locked")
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
