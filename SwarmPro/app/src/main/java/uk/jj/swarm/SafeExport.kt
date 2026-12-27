// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.content.Context
import org.json.JSONObject
import uk.jj.swarm.secure.SecureFiles
import java.io.File
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.security.MessageDigest

/** Explicit Gallery exports only. An encrypted receipt is durable before
 * allowing any private bytes to reach shared storage. One writer at a time
 * prevents the recovery sweep racing a live export. */
object SafeExport {
    private fun receipts(ctx: Context) = File(ctx.filesDir, "secure/export-receipts")
    private fun stage(dir: File, id: String) = File(dir, ".swarm-export-$id.swarm-part")
    private fun identity(file: File): String {
        val a = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(a.isRegularFile && !a.isSymbolicLink)
        // A random 128-bit name is used even on file systems without file keys.
        return a.fileKey()?.toString().orEmpty()
    }

    @Synchronized
    fun write(ctx: Context, dir: File, name: String, size: Long, copy: (OutputStream) -> Unit): File {
        require(name.isNotBlank() && name != "." && name != ".." && File(name).name == name && size >= 0L)
        val epoch = MediaPrivacy.generation
        fun allowed() = !MediaPrivacy.blocked && epoch == MediaPrivacy.generation
        check(allowed())
        val internal = dir.canonicalFile.toPath().startsWith(ctx.filesDir.parentFile!!.canonicalFile.toPath())
        fun valid() = !Files.isSymbolicLink(dir.toPath()) && (if (internal) {
            dir.toPath().normalize().startsWith(ctx.filesDir.parentFile!!.toPath())
        } else dir in SharedStorage.destinations() && SharedStorage.shared(dir))
        check(valid())
        if (!dir.isDirectory) check(dir.mkdirs() || dir.isDirectory)
        check(valid() && allowed())
        val base = dir.canonicalFile
        val id = UUID.randomUUID().toString()
        val part = stage(base, id)
        val receipt = File(receipts(ctx), "$id.receipt")
        var created = false
        var key: String? = null
        val sent = MessageDigest.getInstance("SHA-256")
        try {
            FileChannel.open(part.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
                created = true
                key = identity(part)
                val json = JSONObject().put("dir", base.absolutePath).put("key", key)
                SecureFiles.writeText(ctx, receipt, json.toString())
                val target = Channels.newOutputStream(channel)
                // Cancel writes on lock or erase. Never publish an interrupted file.
                copy(object : OutputStream() {
                    override fun write(b: Int) { check(allowed()); target.write(b); sent.update(b.toByte()) }
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        check(allowed())
                        target.write(b, off, len)
                        sent.update(b, off, len)
                    }
                    override fun flush() { target.flush() }
                })
                channel.force(true)
                check(channel.size() == size)
            }
            check(allowed() && identity(part) == key && part.length() == size)
            // A move can destroy the private original. Verify the staged bytes
            // before publishing and returning a successful copy.
            val received = MessageDigest.getInstance("SHA-256")
            val bytes = ByteArray(256 * 1024)
            try {
                Files.newInputStream(part.toPath(), NOFOLLOW_LINKS).use { input ->
                    while (true) {
                        check(allowed())
                        val count = input.read(bytes)
                        if (count < 0) break
                        received.update(bytes, 0, count)
                    }
                }
            } finally { bytes.fill(0) }
            check(MessageDigest.isEqual(sent.digest(), received.digest()))
            val dest = Store.freeName(base, name)
            check(allowed() && valid() && dir.canonicalFile == base && identity(part) == key)
            Files.move(part.toPath(), dest.toPath())
            return dest
        } finally {
            // Only forget an interrupted write once its plaintext fragment is gone.
            if (created && discard(part, key)) receipt.delete()
        }
    }

    private fun discard(part: File, key: String?): Boolean = try {
        if (Files.notExists(part.toPath(), NOFOLLOW_LINKS)) true
        else if (key == null || identity(part) != key) false
        else {
            Files.delete(part.toPath())
            Files.notExists(part.toPath(), NOFOLLOW_LINKS)
        }
    } catch (_: Exception) { false }

    /** Never glob public folders for deletion. An unrelated file with a similar
     * name or a replacement at the same location must survive a cleanup. */
    @Synchronized
    fun recover(ctx: Context): Boolean {
        val dir = receipts(ctx)
        if (!dir.exists()) return true
        var ok = true
        for (receipt in dir.listFiles() ?: return false) {
            if (!receipt.name.endsWith(".receipt")) continue
            try {
                val id = receipt.nameWithoutExtension
                check(UUID.fromString(id).toString() == id && SecureFiles.isEncrypted(receipt))
                val json = JSONObject(SecureFiles.readText(ctx, receipt))
                val base = File(json.getString("dir"))
                check(base.canonicalFile == base)
                check(discard(stage(base, id), json.getString("key")))
                check(receipt.delete())
            } catch (_: Exception) { ok = false }
        }
        return ok
    }
}
