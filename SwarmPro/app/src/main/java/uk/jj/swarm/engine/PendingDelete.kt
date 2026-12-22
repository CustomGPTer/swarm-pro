// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.engine

import android.content.Context
import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import uk.jj.swarm.Db
import uk.jj.swarm.Store
import uk.jj.swarm.secure.Crypto
import uk.jj.swarm.secure.DataKey
import uk.jj.swarm.secure.SecureFiles
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Only an authenticated receipt for a particular regular file authorises a
 * retry. The old path list, even if wrapped by SecureFiles.upgrade, does not.
 * Callers serialise updates to the journal under the Engine monitor. */
internal class PendingDelete(private val ctx: Context, private val journal: File) {
    private val aad = "swarmpro-pending-delete-v2"
    private val magic = "SWDEL02".toByteArray(Charsets.US_ASCII)
    private val roots = Store.roots(ctx).filter { it.isAbsolute && it.parentFile != null }.map { it.toPath().normalize() }
    private class Entry(val file: File, val id: String, val identity: String, val change: String) {
        val claim get() = File(file.parentFile, ".swarm-wipe-$id")
    }
    private val records = linkedMapOf<String, Entry>()
    private var verified = true

    private fun absent(f: File) = Files.notExists(f.toPath(), NOFOLLOW_LINKS)

    /** Check every component below a trusted application/storage anchor.
     * Android can legitimately alias /data/user/0 to /data/data. */
    private fun allowed(f: File): Boolean {
        if (!f.isAbsolute || f.name.isEmpty() || f.name == ".nomedia") return false
        val p = f.toPath()
        if (p.normalize() != p || roots.none { p != it && p.startsWith(it) }) return false
        val appRoots = listOfNotNull(ctx.filesDir, ctx.getExternalFilesDir(null)).map { it.toPath() }
        val appRoot = appRoots.firstOrNull { p.startsWith(it) }
        val shared = android.os.Environment.getExternalStorageDirectory().toPath()
        val anchor = appRoot ?: shared
        if (appRoot != null) {
            // A custom base directory can never authorise a private settings,
            // key or vault file, even if configured inside the app's own area.
            val downloads = appRoot.resolve("Downloads")
            if (!p.startsWith(downloads) || p == downloads) return false
        } else if (!p.startsWith(shared) || p.startsWith(shared.resolve("Android"))) return false
        val relative = anchor.relativize(p)
        val expected = anchor.toFile().canonicalFile.toPath().resolve(relative)
        if (f.canonicalFile.toPath() != expected) return false
        var current = anchor
        for (part in relative) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) return false
        }
        return true
    }

    /** Device, inode, size and nanosecond modification time survive a
     * same-directory rename. Change time is checked before claiming as well.
     * Refuse files with other links to avoid overwriting unrelated data. */
    private fun stamp(f: File): Pair<String, String> {
        val p = f.toPath()
        check(allowed(f) && Files.isRegularFile(p, NOFOLLOW_LINKS))
        if (Crypto.testRun) {
            val a = Files.readAttributes(p, "unix:dev,ino,nlink,size,lastModifiedTime,ctime", NOFOLLOW_LINKS)
            check((a["nlink"] as Number).toLong() == 1L)
            fun time(key: String) = (a[key] as FileTime).to(TimeUnit.NANOSECONDS)
            return "${a["dev"]}:${a["ino"]}:${a["size"]}:${time("lastModifiedTime")}" to time("ctime").toString()
        }
        val s = Os.lstat(f.absolutePath)
        check(s.st_nlink == 1L && s.st_ino != 0L && android.system.OsConstants.S_ISREG(s.st_mode))
        return "${s.st_dev}:${s.st_ino}:${s.st_size}:${s.st_mtim.tv_sec}:${s.st_mtim.tv_nsec}" to
            "${s.st_ctim.tv_sec}:${s.st_ctim.tv_nsec}"
    }

    private fun load() {
        if (absent(journal)) return
        check(Files.isRegularFile(journal.toPath(), NOFOLLOW_LINKS))
        if (!SecureFiles.isEncrypted(journal)) { verified = false; return }
        val data = SecureFiles.read(ctx, journal)
        if (data.size < magic.size + 28 || !data.copyOfRange(0, magic.size).contentEquals(magic)) {
            verified = false
            return
        }
        val plain = Crypto.gcmDecrypt(data.copyOfRange(magic.size, data.size), DataKey.get(ctx), aad)
        val entries = try { JSONArray(String(plain, Charsets.UTF_8)) } finally { plain.fill(0) }
        for (i in 0 until entries.length()) {
            val obj = entries.getJSONObject(i)
            val file = File(obj.getString("path"))
            val id = obj.getString("id")
            check(UUID.fromString(id).toString() == id)
            records[file.absolutePath] = Entry(file, id, obj.getString("identity"), obj.getString("change"))
        }
    }

    private fun save(): Boolean {
        if (records.isEmpty()) {
            Files.deleteIfExists(journal.toPath())
            return verified && absent(journal)
        }
        val array = JSONArray()
        for (e in records.values) array.put(JSONObject().put("path", e.file.absolutePath)
            .put("identity", e.identity).put("change", e.change).put("id", e.id))
        val plain = array.toString().toByteArray()
        val data = try { magic + Crypto.gcmEncrypt(plain, DataKey.get(ctx), aad) } finally { plain.fill(0) }
        SecureFiles.write(ctx, journal, data)
        return verified && data.contentEquals(SecureFiles.read(ctx, journal))
    }

    fun remember(files: List<File>): Boolean = runCatching {
        load()
        for (f in files.distinct()) {
            if (absent(f)) continue
            try {
                val (key, changed) = stamp(f)
                val previous = records[f.absolutePath]
                check(previous == null || absent(previous.claim))
                records[f.absolutePath] = Entry(f, UUID.randomUUID().toString(), key, changed)
            } catch (_: Exception) { verified = false }
        }
        save()
    }.getOrDefault(false)

    fun completed(files: List<File>): Boolean = runCatching {
        load()
        for (f in files) {
            val entry = records[f.absolutePath] ?: continue
            if (absent(entry.claim) && absent(entry.file)) records.remove(f.absolutePath)
        }
        save()
    }.getOrDefault(false)

    fun finish(keep: Set<String>, uncertain: Boolean = false, activeParts: Set<String> = emptySet()): Boolean = runCatching {
        load()
        for (entry in records.values.toList()) {
            val source = entry.file
            val staged = entry.claim
            try {
                if (!allowed(source) || !allowed(staged)) {
                    // A changed root, new symlink or unexpected location revokes this receipt.
                    verified = false
                    records.remove(source.absolutePath)
                    continue
                }
                if (absent(staged)) {
                    if (absent(source) || source.absolutePath in keep || source.canonicalPath in keep ||
                        source.name in activeParts) {
                        records.remove(source.absolutePath)
                        continue
                    }
                    if (uncertain) { verified = false; continue }
                    val before = stamp(source)
                    if (before.first != entry.identity || before.second != entry.change) {
                        verified = false
                        records.remove(source.absolutePath)
                        continue
                    }
                    // Claim in the same folder. A file created at the original
                    // path during cleanup must never be sent to Store.wipe.
                    Files.move(source.toPath(), staged.toPath())
                    if (!allowed(staged) || runCatching { stamp(staged).first }.getOrNull() != entry.identity) {
                        if (allowed(source) && allowed(staged) && absent(source)) Files.move(staged.toPath(), source.toPath())
                        verified = false
                        records.remove(source.absolutePath)
                        continue
                    }
                }
                // After a crash the claim already exists. Check it independently.
                if (staged.absolutePath in keep || staged.canonicalPath in keep || stamp(staged).first != entry.identity) {
                    verified = false
                    records.remove(source.absolutePath)
                    continue
                }
                if (Store.wipe(ctx, listOf(staged)).isNotEmpty() || !absent(staged)) {
                    verified = false
                    continue
                }
                if (absent(source)) {
                    if (!Db.get(ctx).forgetPaths(listOf(source.absolutePath))) verified = false
                    Store.unindex(ctx, listOf(source.absolutePath))
                }
                records.remove(source.absolutePath)
            } catch (_: Exception) { verified = false }
        }
        save()
    }.getOrDefault(false)
}
