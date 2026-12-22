// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import android.content.Context
import android.media.MediaDataSource
import android.system.Os
import java.io.*
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import javax.crypto.KeyGenerator
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Private POSIX storage. The pathname used by the torrent library is a sparse
 * length marker with no payload. Authenticated 16 KiB pages live in an internal
 * store indexed by the marker inode (stable during moves within Downloads).
 * Only the wrapped content key is persisted. A different Android Keystore key
 * protects every download, including skipped-file piece stores. Existing
 * downloads migrate before the next write. Public files use normal storage.
 */
object PrivateDisk {
    private const val PAGE = 16384
    private const val RECORD = PAGE + 28
    private const val PREFIX = "swarm-pieces-19-"
    private lateinit var downloads: File
    private lateinit var base: File
    private var legacy: File? = null
    private val cache = LinkedHashMap<String, ByteArray>(16, .75f, true)
    private val tests = HashMap<String, ByteArray>()
    private fun clearCache() { cache.values.forEach { it.fill(0) }; cache.clear() }
    @Synchronized fun init(context: Context) {
        val root = context.applicationContext.filesDir.canonicalFile
        val dir = File(root, "secure/pieces19")
        if (::base.isInitialized && dir == base) return
        clearCache()
        downloads = File(root, "Downloads")
        legacy = context.getExternalFilesDir(null)?.let { File(it, "Downloads").canonicalFile }
        base = dir
    }
    @JvmStatic private external fun installBridge(): Int
    @Synchronized fun start(ctx: Context) {
        init(ctx)
        if (!Crypto.testRun) {
            System.loadLibrary("torrent4j")
            check(installBridge() == 19) { "Private storage unavailable" }
        }
        recover()
    }
    private fun inside(f: File, root: File) = f.path.startsWith(root.path + File.separator)
    private fun internal(f: File) = ::downloads.isInitialized && inside(f.canonicalFile, downloads)
    private fun inode(f: File): String {
        val value = if (Crypto.testRun) (Files.getAttribute(f.toPath(), "unix:ino") as Number).toLong()
                    else Os.stat(f.absolutePath).st_ino
        return value.toString()
    }
    private fun index(f: File) = File(base, inode(f))
    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun createKey(name: String): SecretKey {
        if (Crypto.testRun) {
            check(!Crypto.testChipBroken)
            return SecretKeySpec(Crypto.random(32).also { tests[name] = it }, "AES")
        }
        val spec = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build()
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").run { init(spec); generateKey() }
    }
    private fun readKey(name: String): SecretKey {
        if (Crypto.testRun) { check(!Crypto.testChipBroken); return SecretKeySpec(checkNotNull(tests[name]), "AES") }
        return checkNotNull(keyStore().getKey(name, null) as? SecretKey)
    }
    private fun names() = (if (Crypto.testRun) tests.keys.toList() else keyStore().aliases().toList()).filter { it.startsWith(PREFIX) }
    private fun forget(name: String) {
        require(name.startsWith(PREFIX))
        cache.remove(name)?.fill(0)
        if (Crypto.testRun) {
            check(!Crypto.testChipBroken)
            tests.remove(name)?.fill(0)
        } else VaultItemKeys.deleteAndCheck(name)
    }
    private fun alias(dir: File) = PREFIX + dir.name
    private fun key(dir: File): ByteArray {
        val name = alias(dir)
        cache[name]?.let { return it }
        val blob = File(dir, "key").readBytes()
        check(blob.size == 60)
        val raw = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, readKey(name), GCMParameterSpec(128, blob, 0, 12))
            updateAAD(name.toByteArray())
            doFinal(blob, 12, blob.size - 12)
        }
        if (cache.size >= 24) cache.remove(cache.keys.first())?.fill(0)
        cache[name] = raw
        return raw
    }
    private fun drop(dir: File) {
        forget(alias(dir))
        if (dir.exists()) check(dir.deleteRecursively() && !dir.exists())
    }
    private fun allocate(f: File) {
        val dir = index(f)
        // Newly created inode can replace a native part file already unlinked.
        if (dir.exists()) drop(dir)
        check(dir.mkdirs())
        val raw = Crypto.random(32)
        try {
            val name = alias(dir)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, createKey(name))
            c.updateAAD(name.toByteArray())
            check(c.iv.size == 12)
            Crypto.atomicWrite(File(dir, "key"), c.iv + c.doFinal(raw))
            check(MessageDigest.isEqual(raw, key(dir)))
            check(File(dir, "pages").createNewFile())
        } finally { raw.fill(0) }
    }
    @Synchronized fun managed(f: File): Boolean = f.isFile && internal(f) && index(f).isDirectory

    /** Per-write nonce, authenticated inode/page number. A hole is unreceived data. */
    private fun page(raf: RandomAccessFile, dir: File, no: Long): ByteArray {
        val offset = Math.multiplyExact(no, RECORD.toLong())
        if (offset >= raf.length()) return ByteArray(PAGE)
        val b = ByteArray(RECORD)
        raf.seek(offset)
        raf.readFully(b)
        if (b.all { it == 0.toByte() }) return ByteArray(PAGE)
        return Crypto.gcmDecrypt(b, key(dir), "swarm-p19/${dir.name}/$no")
    }
    private fun access(f: File, pos: Long, buf: ByteArray, off: Int, len: Int, writing: Boolean): Int {
        require(pos >= 0 && pos < (1L shl 55) && off >= 0 && len >= 0 && len <= buf.size - off)
        val dir = index(f)
        check(dir.isDirectory && File(dir,"pages").isFile && File(dir,"key").isFile)
        val count = if (writing) len else minOf(len.toLong(), (f.length() - pos).coerceAtLeast(0)).toInt()
        if (count == 0) return 0
        RandomAccessFile(File(dir,"pages"), if (writing) "rw" else "r").use { data ->
            var done = 0
            while (done < count) {
                val no = (pos + done) / PAGE
                val start = ((pos + done) % PAGE).toInt()
                val n = minOf(count - done, PAGE - start)
                val b = if (writing && n == PAGE) ByteArray(PAGE) else page(data, dir, no)
                try {
                    if (writing) {
                        buf.copyInto(b, start, off + done, off + done + n)
                        val enc = Crypto.gcmEncrypt(b, key(dir), "swarm-p19/${dir.name}/$no")
                        data.seek(Math.multiplyExact(no, RECORD.toLong()))
                        data.write(enc)
                    } else b.copyInto(buf, off + done, start, start + n)
                } finally { b.fill(0) }
                done += n
            }
        }
        if (writing && pos + count > f.length()) RandomAccessFile(f, "rw").use { it.setLength(pos + count) }
        return count
    }

    @Synchronized fun encrypt(input: InputStream, dest: File) {
        require(internal(dest))
        dest.parentFile?.mkdirs()
        check(dest.createNewFile())
        val b = ByteArray(128 * 1024)
        try {
            allocate(dest)
            var pos = 0L
            while (true) {
                val n = input.read(b)
                if (n < 0) break
                if (n > 0) { access(dest, pos, b, 0, n, true); pos += n }
            }
            RandomAccessFile(File(index(dest), "pages"), "rw").use { it.fd.sync() }
            RandomAccessFile(dest, "rw").use { it.fd.sync() }
        } catch (t: Throwable) {
            runCatching { try { drop(index(dest)) } finally { dest.delete() } }; throw t
        } finally { b.fill(0) }
    }

    /** Stage a private import and validate every byte before its name becomes live. */
    private fun verifiedCopy(from: File, dest: File) {
        val size = from.length()
        val modified = from.lastModified()
        val id = inode(from)
        val sent = MessageDigest.getInstance("SHA-256")
        val recv = MessageDigest.getInstance("SHA-256")
        java.security.DigestInputStream(input(from), sent).use { encrypt(it, dest) }
        try {
            check(dest.length() == size)
            val buf = ByteArray(256 * 1024)
            try {
                input(dest).use { stream ->
                    while (true) {
                        val n = stream.read(buf)
                        if (n < 0) break
                        recv.update(buf, 0, n)
                    }
                }
            } finally { buf.fill(0) }
            check(MessageDigest.isEqual(sent.digest(), recv.digest()))
            check(from.isFile && inode(from) == id && from.length() == size && from.lastModified() == modified)
        } catch (t: Throwable) { destroy(dest); throw t }
    }

    // Native rename / cross-volume moves bypass stdio. For a multi-file import,
    // keep sources in place until libtorrent commits the complete group.
    // Results: 0 moved, 1 standard public operation, 2 copied, 3 absent.
    @JvmStatic fun moveNative(src: ByteArray, dst: ByteArray, group: Int): Int = synchronized(this) {
        val a = File(src.decodeToString(throwOnInvalidSequence = true))
        val b = File(dst.decodeToString(throwOnInvalidSequence = true))
        require(::base.isInitialized && a.isAbsolute && b.isAbsolute)
        val from = a.canonicalFile
        val to = b.canonicalFile
        require(!inside(a,downloads) || internal(from))
        require(!inside(b,downloads) || internal(to))
        require(!Files.isSymbolicLink(a.toPath()) && !Files.isSymbolicLink(b.toPath()))
        if (!internal(to)) {
            check(!internal(from) && legacy?.let { inside(to,it) || inside(from,it) } != true)
            return@synchronized 1
        }
        if (Files.notExists(from.toPath())) return@synchronized 3
        if (from == to) return@synchronized 0
        check(from.isFile && Files.notExists(to.toPath()))
        to.parentFile?.mkdirs()
        if (managed(from)) {
            Files.move(from.toPath(), to.toPath())
            return@synchronized 0
        }
        val stage = File(to.parentFile, ".${UUID.randomUUID()}.sw19migrate")
        verifiedCopy(from, stage)
        try { Files.move(stage.toPath(), to.toPath()) }
        finally { if (stage.exists()) destroy(stage) }
        if (group != 0) return@synchronized 2
        if (!from.delete()) {
            if (from.isFile) destroy(to)
            error("Could not remove the source of a private import")
        }
        0
    }

    // Return codes used by swarm_disk.cpp. Missing files must go through the
    // library's ordinary ENOENT/create path. A bridge failure is always EIO.
    @JvmStatic fun openNative(path: ByteArray, flags: Int): Long = synchronized(this) { openInternal(path, flags) }
    private fun openInternal(path: ByteArray, flags: Int): Long {
        val raw = File(path.decodeToString(throwOnInvalidSequence = true))
        val f = raw.canonicalFile
        check(::base.isInitialized && raw.isAbsolute && flags in 0..3)
        if (inside(raw, downloads)) check(internal(f)) { "Private path escaped its folder" }
        if (flags == 3) {
            require(f.name.endsWith(".parts"))
            if (!internal(f)) return -1L
            if (!f.exists()) return 0L
            when (destroy(f)) {
                true -> return 0L
                false -> error("Could not erase piece key")
                null -> { check(uk.jj.swarm.LegacyErase.overwrite(f) && f.delete()); return 0L }
            }
        }
        if (!internal(f)) {
            // Older app-external private folders must be moved inside before
            // adding more data. Never write plaintext into them.
            if (flags != 0 && legacy?.let { inside(f, it) } == true) error("Move older downloads inside first")
            return -1L
        }
        if (!f.exists()) {
            if (flags != 2) return -2L
            check(f.createNewFile())
            try { allocate(f) } catch (t: Throwable) { runCatching { try { drop(index(f)) } finally { f.delete() } }; throw t }
        } else if (!managed(f)) {
            if (flags == 0) return -1L // legacy read, never opens for writing
            val temp = File(f.parentFile, ".${UUID.randomUUID()}.sw19migrate")
            val previous = inode(f)
            val modified = f.lastModified()
            verifiedCopy(f, temp)
            try {
                check(temp.length() == f.length() && inode(f) == previous && modified == f.lastModified())
                // Keep a descriptor to the old inode. Only overwrite it after
                // atomically committing the encrypted replacement.
                RandomAccessFile(f, "rw").use { old ->
                    Files.move(temp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    val zero = ByteArray(128 * 1024)
                    var rest = old.length()
                    while (rest > 0) {
                        val n = minOf(zero.size.toLong(), rest).toInt()
                        old.write(zero,0,n)
                        rest -= n
                    }
                    old.fd.sync()
                }
            } finally { if (temp.exists()) destroy(temp) }
        }
        key(index(f))
        return f.length()
    }

    @JvmStatic fun ioNative(path: ByteArray, position: Long, data: ByteArray, write: Int): Int = synchronized(this) {
        val f = File(path.decodeToString(throwOnInvalidSequence = true)).canonicalFile
        check(managed(f))
        access(f, position, data, 0, data.size, write != 0)
    }
    @Synchronized fun destroy(f: File): Boolean? {
        return try {
            if (!managed(f)) null else {
                drop(index(f))
                check(f.delete() && !f.exists())
                true
            }
        } catch (_: Exception) { false }
    }
    /** Never infer orphanhood from an unsuccessful directory listing. */
    @Synchronized fun recover() {
        fun missing(file: File) = Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
        if (missing(base)) { names().forEach { forget(it) }; return }
        check(base.isDirectory && !Files.isSymbolicLink(base.toPath()))
        val keep = HashSet<String>()
        fun visit(dir: File) {
            for (f in checkNotNull(dir.listFiles())) {
                if (Files.isSymbolicLink(f.toPath())) continue
                val attr = Files.readAttributes(f.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                if (attr.isDirectory) visit(f)
                else if (attr.isRegularFile) {
                    if (f.name.startsWith(".") && f.name.endsWith(".sw19migrate") &&
                        VaultItemKeys.validId(f.name.removePrefix(".").removeSuffix(".sw19migrate")) && managed(f)) {
                        check(destroy(f) == true)
                    } else keep += inode(f)
                }
            }
        }
        if (!missing(downloads)) {
            check(downloads.isDirectory && !Files.isSymbolicLink(downloads.toPath()))
            visit(downloads)
        }
        for (d in checkNotNull(base.listFiles())) if (d.name !in keep) drop(d)
        for (a in names()) if (missing(File(base, a.removePrefix(PREFIX)))) forget(a)
    }
    @Synchronized fun purgeAll(): Boolean = runCatching {
        clearCache()
        names().forEach { forget(it) }
        check(names().isEmpty())
        !base.exists() || (base.deleteRecursively() && !base.exists())
    }.getOrDefault(false)

    class Reader internal constructor(private val f: File) : Closeable {
        private var pos = 0L
        private val protectedInode = if (managed(f)) inode(f) else null
        private val plain = if (protectedInode == null) RandomAccessFile(f, "r") else null
        private var closed = false
        fun length(): Long = f.length()
        fun seek(value: Long) { require(value >= 0); pos = value; plain?.seek(value) }
        fun read(buf: ByteArray, off: Int, len: Int): Int = synchronized(PrivateDisk) {
            check(!closed)
            if (len == 0) return@synchronized 0
            if (plain != null) return@synchronized plain.read(buf, off, len)
            check(managed(f) && inode(f) == protectedInode)
            val used = access(f, pos, buf, off, len, false)
            pos += used
            if (used == 0) -1 else used
        }
        override fun close() { synchronized(PrivateDisk) { closed = true; plain?.close() } }
    }
    @Synchronized fun reader(f: File) = Reader(f)
    @Synchronized fun input(f: File): InputStream {
        if (!managed(f)) return f.inputStream()
        val r = reader(f)
        return object : InputStream() {
            override fun read(): Int = ByteArray(1).let { if (read(it,0,1) < 0) -1 else it[0].toInt() and 255 }
            override fun read(b: ByteArray, off: Int, len: Int) = r.read(b, off, len)
            override fun close() = r.close()
        }
    }
    fun media(f: File): MediaDataSource = object : MediaDataSource() {
        private val r = reader(f)
        override fun getSize() = r.length()
        @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            r.seek(position); return r.read(buffer, offset, size)
        }
        override fun close() = r.close()
    }
}
