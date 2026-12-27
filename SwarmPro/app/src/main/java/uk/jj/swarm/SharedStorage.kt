// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.content.Context
import android.os.Environment
import android.system.Os
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import uk.jj.swarm.secure.Crypto
import uk.jj.swarm.search.Http

/** Review previous destinations without creating them or modifying user files. */
internal object SharedStorage {
    data class Report(val occupied: Int, val removed: Int, val unknown: Boolean)

    @Suppress("DEPRECATION")
    fun shared(path: File): Boolean = runCatching {
        val root = Environment.getExternalStorageDirectory().absoluteFile.toPath()
        val target = path.toPath()
        if (!target.isAbsolute || target != target.normalize() || !target.startsWith(root) ||
            target == root || target.startsWith(root.resolve("Android"))) return false
        var current = root
        for (part in root.relativize(target)) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) return false
        }
        path.canonicalFile.toPath() == root.toFile().canonicalFile.toPath().resolve(root.relativize(target))
    }.getOrDefault(false)

    fun destinations() = listOf("film.mp4", "audio.mp3", "image.jpg", "file.pdf").map(Store::galleryDir).distinct()
    @Synchronized fun review(ctx: Context, clean: Boolean): Report {
        var occupied = 0
        var removed = 0
        var unknown = !hasAllFiles()
        val defaults = destinations()
        for (dir in (defaults + File(Prefs.baseDir)).distinct()) {
            try {
                if (!shared(dir) || Store.isPrivate(ctx, dir)) { unknown = true; continue }
                if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) continue
                if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) { unknown = true; continue }
                val list = dir.list()
                if (list == null) { unknown = true; continue }
                if (list.isNotEmpty()) { occupied++; continue }
                // Never remove a custom destination, a file (even the old probe), or a child.
                // The trailing slash forces directory semantics, even if a regular
                // file replaces the directory between the check and removal.
                if (clean && dir in defaults && dir.name == "Swarm Pro" && shared(dir)) {
                    if (Crypto.testRun) Files.delete(dir.toPath()) else Os.remove(dir.absolutePath + "/")
                    removed++
                }
            } catch (_: Exception) { unknown = true }
        }
        return Report(occupied, removed, unknown)
    }

    /** Read-only watch folder. A private digest replaces .added/.invalid files and public deletes. */
    fun scan(add: (ByteArray) -> Boolean) {
        if (!Prefs.watchOn || Prefs.recoveryRequired) return
        val dir = File(Prefs.watchDir)
        if (!shared(dir) || !dir.isDirectory) return
        val files = dir.listFiles { f -> f.name.endsWith(".torrent", true) &&
            Files.isRegularFile(f.toPath(), NOFOLLOW_LINKS) } ?: return
        if (files.size > 10000) { Ui.say("Too many watch files. Choose a smaller folder."); return }
        val seen = Prefs.getS("watchSeen193", "").lineSequence().filter { it.isNotEmpty() }.toHashSet()
        val current = linkedSetOf<String>()
        var attempts = 0
        for (f in files) {
            if (!Prefs.watchOn || Prefs.recoveryRequired || Prefs.watchDir != dir.path) return
            if (!shared(f) || f.length() !in 1L..Http.MAX_TORRENT) continue
            val id = java.security.MessageDigest.getInstance("SHA-256")
                .digest(("${f.absolutePath}\u0000${f.length()}\u0000${f.lastModified()}").toByteArray())
                .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            if (id in seen) { current.add(id); continue }
            if (attempts++ >= 20) continue
            try {
                val data = Files.newInputStream(f.toPath(), NOFOLLOW_LINKS).use { Http.readUpTo(it, Http.MAX_TORRENT) } ?: continue
                if (add(data)) current.add(id)
            } catch (_: Exception) { /* Nothing to write into the watch folder. */ }
        }
        if (current != seen && !Prefs.recoveryRequired) Prefs.setQuiet("watchSeen193", current.joinToString("\n"))
    }
}
