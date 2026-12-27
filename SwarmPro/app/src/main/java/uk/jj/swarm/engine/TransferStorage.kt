// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.engine

import android.content.Context
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.FileStorage
import org.libtorrent4j.TorrentInfo
import uk.jj.swarm.*
import uk.jj.swarm.secure.PrivateDisk
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Applies to the saved root, libtorrent's own rename map and the app's move records. */
internal object TransferStorage {
    fun privatePath(ctx: Context, file: File): Boolean = runCatching {
        val root = Store.privateRoot(ctx)
        val path = file.toPath()
        require(file.isAbsolute && path == path.normalize())
        val parent = listOf(root.toPath(), root.canonicalFile.toPath()).first { path.startsWith(it) }
        val rel = parent.relativize(path)
        require(file.canonicalFile.toPath() == root.canonicalFile.toPath().resolve(rel))
        var here = parent
        for (part in rel) {
            here = here.resolve(part)
            require(!Files.isSymbolicLink(here))
        }
        true
    }.getOrDefault(false)

    fun child(root: File, name: String): File {
        val file = File(name)
        require(name.isNotEmpty() && !file.isAbsolute && file.toPath() == file.toPath().normalize())
        val result = File(root, name)
        require(result.canonicalFile.toPath() == root.canonicalFile.toPath().resolve(name))
        require(result.canonicalFile != root.canonicalFile)
        return result
    }

    fun permits(ctx: Context, params: AddTorrentParams, moved: Map<Int,String> = emptyMap()): Boolean = runCatching {
        val root = File(params.savePath)
        require(privatePath(ctx, root))
        require(moved.values.all { privatePath(ctx, File(it)) })
        for ((_, name) in params.swig().get_renamed_files()) {
            val file = if (File(name).isAbsolute) File(name) else child(root, name)
            require(privatePath(ctx, file))
        }
        true
    }.getOrDefault(false)

    // Use a new private directory so a failed import cannot overwrite an existing download.
    // Public originals are never removed or opened for writing.
    fun snapshot(ctx: Context, ti: TorrentInfo, source: File, moved: Map<Int,String>,
                 skip: Set<Int>, selected: File? = null, active: () -> Boolean): File {
        val dir = Files.createTempDirectory(Store.privateRoot(ctx).toPath(), "Imported-").toFile()
        val fs = ti.files()
        try {
            val chosen = selected?.canonicalFile?.toPath()
            val old = Store.oldPrivateRoot(ctx)?.canonicalFile?.toPath()
            for (i in 0 until fs.numFiles()) {
                if (fs.padFileAt(i) || i in skip) continue
                check(active())
                require(!fs.fileFlags(i).and_(FileStorage.FLAG_SYMLINK).non_zero())
                val name = fs.filePath(i)
                val from = moved[i]?.let { File(it) } ?: child(source, name)
                val path = from.canonicalFile.toPath()
                require(SharedStorage.shared(from) || privatePath(ctx, from) ||
                    (old != null && path.startsWith(old) && from.toPath().normalize() == path))
                if (chosen != null) require(path.startsWith(chosen))
                if (selected == null && Files.notExists(from.toPath(), NOFOLLOW_LINKS)) continue
                check(Files.isRegularFile(from.toPath(), NOFOLLOW_LINKS))
                check(if (selected == null) from.length() <= fs.fileSize(i) else from.length() == fs.fileSize(i))
                PrivateDisk.verifiedCopy(from, child(dir, name))
            }
            check(active())
            return dir
        } catch (t: Throwable) {
            discard(ctx, dir)
            throw t
        }
    }

    fun discard(ctx: Context, dir: File) {
        if (dir.parentFile != Store.privateRoot(ctx) || !dir.name.startsWith("Imported-") || !privatePath(ctx, dir)) return
        for (f in dir.walkBottomUp().onEnter { !Files.isSymbolicLink(it.toPath()) }) {
            if (f.isFile && !Files.isSymbolicLink(f.toPath())) PrivateDisk.destroy(f)
            else if (f.isDirectory && !Files.isSymbolicLink(f.toPath())) f.delete()
        }
    }
}
