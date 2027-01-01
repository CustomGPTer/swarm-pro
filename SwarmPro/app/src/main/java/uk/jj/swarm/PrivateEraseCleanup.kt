// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.NotificationManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebStorage
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import uk.jj.swarm.play.CoverCache
import uk.jj.swarm.search.SourceHealth
import uk.jj.swarm.secure.DataKey
import uk.jj.swarm.secure.PrivateStore
import uk.jj.swarm.secure.SecureFiles
import uk.jj.swarm.secure.SecurePrefs

/** Clear app-owned auxiliary data without walking public folders or following links. */
internal object PrivateEraseCleanup {
    private fun remove(root: File) {
        val path = root.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
        check(Files.notExists(path, NOFOLLOW_LINKS))
    }

    // WebView can hold open files and write again after its last window is gone.
    // Remove the on-disk profiles only from a clean process, before WebView loads.
    internal fun clearBrowser(ctx: Context, coldStart: Boolean): Boolean {
        val roots = listOf(File(ctx.dataDir, "app_webview"), File(ctx.cacheDir, "WebView"))
        if (roots.all { Files.notExists(it.toPath(), NOFOLLOW_LINKS) }) return false
        if (coldStart) {
            roots.forEach { remove(it) }
            return false
        }
        Handler(Looper.getMainLooper()).post {
            runCatching { WebStorage.getInstance().deleteAllData() }
            runCatching { CookieManager.getInstance().removeAllCookies(null) }
        }
        return true
    }

    /**
     * 1.9.7: the key that encrypted the history, settings and transfer records is replaced, so copies of what was just
     * erased can't be opened even if the phone's storage still holds them. What is left is written again under the new
     * key: the kept network settings, and the records of transfers in public folders.
     */
    fun replaceKey(ctx: Context, store: PrivateStore) = DataKey.replace(ctx) {
        check(SecurePrefs.renew())
        check(store.renew())
        val resume = File(ctx.filesDir, "resume")
        if (resume.exists()) checkNotNull(resume.listFiles()).forEach { SecureFiles.renew(ctx, it) }
    }

    fun clear(ctx: Context, coldStart: Boolean): Boolean {
        SourceHealth.erase(ctx)
        check(CoverCache.sweep(ctx))
        ctx.getSystemService(NotificationManager::class.java)?.cancelAll()
        remove(File(ctx.cacheDir, "meta"))
        remove(File(ctx.filesDir, "blocklist.txt"))
        remove(File(ctx.filesDir, "secure/export-receipts"))
        // Interrupted atomic writes can leave encrypted side files. Only remove
        // known temporary names in these two private directories.
        for (dir in listOf(ctx.filesDir, File(ctx.filesDir, "secure"))) {
            checkNotNull(dir.listFiles()).filter {
                (it.name.startsWith(".") && it.name.endsWith(".part")) ||
                    (it.name.startsWith("guard-") && it.name.endsWith(".partial"))
            }.forEach { remove(it) }
        }
        return clearBrowser(ctx, coldStart)
    }
}
