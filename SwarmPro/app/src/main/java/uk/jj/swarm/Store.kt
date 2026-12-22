// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import uk.jj.swarm.secure.PrivateDisk
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * Where downloads live, and how they move between Swarm's private storage and the phone's gallery.
 *
 * Private: inside Swarm Pro's own storage. Since 1.2 that is its internal storage, which the gallery, other apps and a
 * computer plugged in by USB can't see. 1.1.3 and earlier used Android/data/uk.jj.swarmpro/files/Downloads, which
 * the gallery and other apps can't see either, but a computer over USB can; files there still count as private, and
 * Settings can move them inside. Android deletes both if Swarm Pro is uninstalled.
 * Gallery: Movies/Swarm, Music/Swarm or Pictures/Swarm, where the phone's own apps show it.
 * Older downloads kept in Download/Swarm count as in the gallery too.
 */
object Store {
    fun privateRoot(c: Context): File {
        val f = File(c.filesDir, "Downloads")
        f.mkdirs()
        // Belt and braces: the media scanner already ignores app folders, and this marks it as not for galleries.
        try { File(f, ".nomedia").let { if (!it.exists()) it.createNewFile() } } catch (_: Exception) { }
        return f
    }

    /** Where 1.1.3 and earlier kept private downloads (still private, but visible to a computer over USB). */
    fun oldPrivateRoot(c: Context): File? = c.getExternalFilesDir(null)?.let { File(it, "Downloads") }

    fun privateRoots(c: Context): List<File> = listOfNotNull(privateRoot(c), oldPrivateRoot(c)?.takeIf { it.isDirectory })

    fun isPrivate(c: Context, f: File): Boolean {
        val roots = listOfNotNull(c.filesDir.parentFile, c.getExternalFilesDir(null)?.parentFile)
        return try {
            val absolute = f.absoluteFile.toPath().normalize()
            val resolved = f.canonicalFile.toPath()
            roots.any { absolute.startsWith(it.toPath()) || resolved.startsWith(it.canonicalFile.toPath()) }
        } catch (_: Exception) { true }
    }

    /** Send only paths on shared storage to Android's media services.
     * Inaccessible paths and app-specific Android/data stay private. */
    internal fun publicPaths(c: Context, paths: Collection<String>): List<String> {
        val base = try { Environment.getExternalStorageDirectory().canonicalFile.toPath() } catch (_: Exception) { return emptyList() }
        return paths.distinct().filter { path ->
            try {
                val file = File(path)
                val p = file.canonicalFile.toPath()
                file.isAbsolute && p.startsWith(base) && !p.startsWith(base.resolve("Android")) &&
                    !file.name.startsWith(".") && !isPrivate(c, file)
            } catch (_: Exception) { false }
        }
    }

    private fun pub(type: String) = Environment.getExternalStoragePublicDirectory(type)

    /** The gallery folder a file goes to when it is added to the gallery. */
    fun galleryDir(name: String): File = File(pub(when {
        Kind.isVideo(name) -> Environment.DIRECTORY_MOVIES
        Kind.isAudio(name) -> Environment.DIRECTORY_MUSIC
        Kind.ext(name) in Kind.IMAGE -> Environment.DIRECTORY_PICTURES
        else -> Environment.DIRECTORY_DOWNLOADS
    }), "Swarm Pro")

    /** The folders Swarm puts things in, public and private, for listing and for tidying up empty folders. */
    fun roots(c: Context): List<File> = (privateRoots(c) + listOf(File(Prefs.defaultBase), File(Prefs.baseDir),
        File(pub(Environment.DIRECTORY_MOVIES), "Swarm Pro"), File(pub(Environment.DIRECTORY_MUSIC), "Swarm Pro"), File(pub(Environment.DIRECTORY_PICTURES), "Swarm Pro"))).distinctBy { it.absolutePath }

    /** A name that isn't taken in [dir]: "Film.mkv", then "Film (2).mkv" and so on. */
    fun freeName(dir: File, name: String): File {
        var f = File(dir, name); var n = 2
        val stem = name.substringBeforeLast('.', name); val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
        while (f.exists()) f = File(dir, "$stem ($n)$ext").also { n++ }
        return f
    }

    /** Tells the phone's media list about files (new ones appear in the gallery; ones that are gone disappear). */
    fun scan(c: Context, paths: Collection<String>) {
        val visible = publicPaths(c, paths)
        if (visible.isNotEmpty()) try { MediaScannerConnection.scanFile(c, visible.toTypedArray(), null, null) } catch (_: Exception) { }
    }

    /** Ask Android to unindex missing shared files. Existing copies and
     * thumbnails maintained by other apps are outside our control. */
    fun unindex(c: Context, paths: Collection<String>) {
        val visible = publicPaths(c, paths).filter { Files.notExists(File(it).toPath(), NOFOLLOW_LINKS) }
        if (visible.isEmpty()) return
        val uri = MediaStore.Files.getContentUri("external")
        for (chunk in visible.chunked(200)) {
            try { c.contentResolver.delete(uri, "_data IN (${chunk.joinToString(",") { "?" }})", chunk.toTypedArray()) } catch (_: Exception) { }
        }
        // Scanning a path whose file is gone also drops its entry, in case the delete above was refused.
        scan(c, visible.filter { !File(it).exists() })
    }

    /** Deletes empty folders from [start] upwards, stopping at Swarm's own folders. */
    fun pruneEmpty(c: Context, start: File?) {
        // Never remove a shared parent or another app's .nomedia marker.
        val stops = privateRoots(c).map { it.absolutePath }.toSet() + setOf(pub(Environment.DIRECTORY_MOVIES).absolutePath, pub(Environment.DIRECTORY_MUSIC).absolutePath,
            pub(Environment.DIRECTORY_PICTURES).absolutePath, pub(Environment.DIRECTORY_DOWNLOADS).absolutePath)
        val own = roots(c).map { it.absoluteFile.toPath().normalize() }
        var d = start
        while (d != null && d.isDirectory && d.absolutePath !in stops) {
            val path = d.absoluteFile.toPath().normalize()
            if (own.none { path.startsWith(it) } || Files.isSymbolicLink(path)) break
            if (d.listFiles()?.isEmpty() != true) break
            if (!d.delete()) break
            d = d.parentFile
        }
    }

    /** Revoke active access before opening the file for destruction. */
    private fun revoke(c: Context, files: Collection<File>): Set<File> {
        val failed = linkedSetOf<File>()
        val paths = files.map { it.absolutePath }.toSet()
        uk.jj.swarm.play.PlayerActivity.revokePaths(paths)
        Cast.revoke(paths)
        for (f in files) if (!isPrivate(c, f)) {
            val uri = try {
                androidx.core.content.FileProvider.getUriForFile(c, BuildConfig.APPLICATION_ID + ".files", f)
            } catch (_: IllegalArgumentException) { continue } // Outside the configured provider roots.
            catch (_: Exception) { failed += f; continue }
            try { c.revokeUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            catch (_: Exception) { failed += f }
        }
        return failed
    }

    internal fun purgeMedia(paths: Set<String>) {
        if (Ui.viewImage.value?.pics?.any { p -> p.item?.let { "vault:" + it.id in paths } == true ||
                p.file?.absolutePath?.let { it in paths } == true } == true) Ui.viewImage.value = null
        uk.jj.swarm.ui.Pictures.wipe()
        uk.jj.swarm.ui.clearMediaThumbnails()
        Covers.wipe()
    }

    /** Report both leftover files and cleanup that could not be verified.
     * Never recurse through symlinks or through arbitrary public directories. */
    fun wipe(c: Context, files: Collection<File>): List<File> {
        val targets = files.distinctBy { it.absolutePath }
        if (targets.isEmpty()) return emptyList()
        val paths = targets.map { it.absolutePath }.toSet()
        val failed = linkedSetOf<File>()
        failed += revoke(c, targets)
        for (file in targets) {
            val path = file.toPath()
            try {
                if (Files.isSymbolicLink(path)) {
                    // Never destroy the target's content key through a link.
                    Files.deleteIfExists(path)
                    continue
                }
                if (!Files.isDirectory(path, NOFOLLOW_LINKS)) {
                    when (PrivateDisk.destroy(file)) {
                        true -> continue
                        false -> { failed += file; continue }
                        null -> Unit
                    }
                }
                if (Files.notExists(path, NOFOLLOW_LINKS)) continue
                if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
                    check(privateRoots(c).any { root ->
                        val dir = file.canonicalFile.toPath()
                        val base = root.canonicalFile.toPath()
                        dir != base && dir.startsWith(base)
                    })
                    if (wipe(c, checkNotNull(file.listFiles()).toList()).isNotEmpty()) failed += file
                } else if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                    if (!LegacyErase.overwrite(file)) failed += file
                }
                Files.deleteIfExists(path)
            } catch (_: Exception) { failed += file }
        }
        // Keep inaccessible files discoverable for retry. Never send a
        // private path, even if it has already disappeared, to MediaStore.
        val gone = targets.filter { runCatching { Files.notExists(it.toPath(), NOFOLLOW_LINKS) }.getOrDefault(false) }
        unindex(c, gone.map { it.absolutePath })
        failed += targets - gone.toSet()
        if (!Db.get(c).forgetPaths(paths)) failed += targets
        purgeMedia(paths)
        for (dir in gone.mapNotNull { it.parentFile }.distinct()) pruneEmpty(c, dir)
        return failed.toList()
    }

    /** Moves a file that isn't part of any torrent (for example from one that was removed but kept its files). */
    fun moveLoose(c: Context, from: File, to: File): Boolean {
        if (!from.isFile || to.exists()) return false
        return try {
            val root = privateRoot(c).canonicalFile.toPath()
            val size = from.length()
            val actual = if (to.canonicalFile.toPath().startsWith(root)) {
                to.parentFile?.mkdirs()
                val sent = java.security.MessageDigest.getInstance("SHA-256")
                java.security.DigestInputStream(PrivateDisk.input(from), sent).use { input -> PrivateDisk.encrypt(input, to) }
                try {
                    check(to.isFile && to.length() == size && from.length() == size)
                    val received = java.security.MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(256 * 1024)
                    try {
                        PrivateDisk.input(to).use { input ->
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                received.update(buf, 0, n)
                            }
                        }
                    } finally { buf.fill(0) }
                    check(java.security.MessageDigest.isEqual(sent.digest(), received.digest()))
                } catch (_: Exception) {
                    PrivateDisk.destroy(to)
                    return false
                }
                to
            } else {
                SafeExport.write(c, checkNotNull(to.parentFile), to.name, size) { out ->
                    PrivateDisk.input(from).use { input -> input.copyTo(out, 1024 * 1024) }
                }
            }
            Db.get(c).movePath(from.absolutePath, actual.absolutePath)
            // If the source deletion fails, keep the verified destination.
            // A partial overwrite of the original means it may be the only intact copy.
            wipe(c, listOf(from)).isEmpty() && actual.canonicalFile == to.canonicalFile
        } catch (_: Exception) { false }
    }
}

/** 1.7: the watch folder's leftovers. */
object WatchFolder {
    /**
     * 1.7: up to 1.6 each added .torrent was left in the watch folder as "<name>.torrent.added". Those copies listed
     * everything added, in a public folder, so they are deleted once, the first time 1.7 starts.
     */
    fun tidy(c: Context) {
        if (Prefs.getB("watchTidied17", false)) return
        try {
            val dir = File(Prefs.watchDir)
            val old = dir.listFiles { f -> f.isFile && f.name.endsWith(".torrent.added", true) }.orEmpty()
            for (f in old) f.delete()
            Store.unindex(c, old.map { it.absolutePath })
        } catch (e: Exception) { }
        Prefs.setBQuiet("watchTidied17", true)
    }

}
