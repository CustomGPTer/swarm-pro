// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.provider.MediaStore
import java.io.File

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
        val p = f.absolutePath
        val ext = c.getExternalFilesDir(null)?.absolutePath
        return (ext != null && p.startsWith(ext)) || p.startsWith(c.filesDir.absolutePath)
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
        if (paths.isNotEmpty()) try { MediaScannerConnection.scanFile(c, paths.toTypedArray(), null, null) } catch (_: Exception) { }
    }

    /** Removes files from the phone's media list, so the gallery and its thumbnails forget them. */
    fun unindex(c: Context, paths: Collection<String>) {
        if (paths.isEmpty()) return
        val uri = MediaStore.Files.getContentUri("external")
        for (chunk in paths.chunked(200)) {
            try { c.contentResolver.delete(uri, "_data IN (${chunk.joinToString(",") { "?" }})", chunk.toTypedArray()) } catch (_: Exception) { }
        }
        // Scanning a path whose file is gone also drops its entry, in case the delete above was refused.
        scan(c, paths.filter { !File(it).exists() })
    }

    /** Deletes empty folders from [start] upwards, stopping at Swarm's own folders. */
    fun pruneEmpty(c: Context, start: File?) {
        // Stops at Swarm's private folder and the phone's own Movies, Music, Pictures and Download folders; an empty
        // Swarm folder inside those goes too, so nothing is left to show Swarm was used.
        val stops = privateRoots(c).map { it.absolutePath }.toSet() + setOf(pub(Environment.DIRECTORY_MOVIES).absolutePath, pub(Environment.DIRECTORY_MUSIC).absolutePath,
            pub(Environment.DIRECTORY_PICTURES).absolutePath, pub(Environment.DIRECTORY_DOWNLOADS).absolutePath)
        var d = start
        while (d != null && d.isDirectory && d.absolutePath !in stops) {
            val left = d.listFiles()?.filter { it.name != ".nomedia" } ?: break
            if (left.isNotEmpty()) break
            d.listFiles()?.forEach { it.delete() }
            if (!d.delete()) break
            d = d.parentFile
        }
    }

    /**
     * Deletes files so nothing is left behind: the files themselves, their entries in the phone's media list
     * (with their gallery thumbnails), Swarm's play positions for them, and any folders left empty.
     * Returns any file that is still there afterwards, so the caller can say so rather than claim it has gone.
     */
    fun wipe(c: Context, files: Collection<File>): List<File> {
        val paths = files.map { it.absolutePath }.distinct()
        Db.get(c).forgetPaths(paths)
        for (f in files) if (f.exists()) { if (f.isDirectory) f.deleteRecursively() else f.delete() }
        // Taking a gallery file out of the phone's media list also deletes it, which can work when a plain delete is
        // refused (a gallery file Swarm saved before All files access was turned off).
        unindex(c, paths)
        for (dir in files.mapNotNull { it.parentFile }.distinctBy { it.absolutePath }) pruneEmpty(c, dir)
        val left = files.filter { it.exists() }
        // Anything still there stays in the gallery list, so it can be found and deleted by hand.
        if (left.isNotEmpty()) scan(c, left.filter { it.isFile }.map { it.absolutePath })
        return left
    }

    /** Moves a file that isn't part of any torrent (for example from one that was removed but kept its files). */
    fun moveLoose(c: Context, from: File, to: File): Boolean {
        to.parentFile?.mkdirs()
        if (!from.renameTo(to)) {
            try { from.inputStream().use { i -> to.outputStream().use { o -> i.copyTo(o, 1 shl 20) } } } catch (e: Exception) { to.delete(); return false }
            if (to.length() != from.length()) { to.delete(); return false }
            from.delete()
        }
        Db.get(c).movePath(from.absolutePath, to.absolutePath)
        return true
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
