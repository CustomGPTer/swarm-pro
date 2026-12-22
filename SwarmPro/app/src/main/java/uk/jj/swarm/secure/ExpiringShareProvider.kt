// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import java.io.FileNotFoundException
import java.util.UUID
import uk.jj.swarm.AppLock
import uk.jj.swarm.Kind

/**
 * One fresh URI per file per share. There are no plaintext copies. A process restart drops
 * every grant, and every read (including an already open descriptor) checks its deadline.
 */
class ExpiringShareProvider : ContentProvider() {
    private class Grant(val item: Vault.Item, val epoch: Long, val expiry: Long) {
        var reader: Vault.Reader? = null
        var opens = 0
        fun close() { reader?.close(); reader = null }
    }

    companion object {
        private const val TTL = 30 * 60_000L
        private val grants = mutableMapOf<Uri, Grant>()
        private val worker by lazy { Handler(HandlerThread("vault-share").apply { start() }.looper) }
        private fun usable(g: Grant) = !SecurePrefs.networkBlocked && Keyring.unlocked &&
            !AppLock.locked.value && Keyring.epoch == g.epoch && SystemClock.elapsedRealtime() < g.expiry

        fun mint(ctx: Context, item: Vault.Item): Uri {
            val uri = Uri.Builder().scheme("content").authority(ctx.packageName + ".vaultshare")
                .appendPath(UUID.randomUUID().toString()).build()
            val app = ctx.applicationContext
            synchronized(grants) {
                val g = Grant(item, Keyring.epoch, SystemClock.elapsedRealtime() + TTL)
                check(usable(g) && Vault.available(app, item.id)) { "The vault item is no longer available" }
                grants[uri] = g
            }
            worker.postDelayed({ revokeOne(app, uri) }, TTL)
            return uri
        }

        private fun revokeOne(ctx: Context, uri: Uri) {
            synchronized(grants) { grants.remove(uri)?.close() }
            try { ctx.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        }

        fun revoke(ctx: Context) = revokeMatching(ctx, null)
        internal fun revokeItem(ctx: Context, id: String) = revokeMatching(ctx, id)

        private fun revokeMatching(ctx: Context, id: String?) {
            // Revoke in the provider first, so even an open descriptor cannot
            // read during system permission cleanup or after a Binder failure.
            val uris = synchronized(grants) {
                grants.filterValues { id == null || it.item.id == id }.keys.toList().also { selected ->
                    selected.forEach { grants.remove(it)?.close() }
                }
            }
            uris.forEach { uri ->
                try { ctx.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            }
        }
    }

    override fun onCreate() = true
    private fun lookup(uri: Uri) = synchronized(grants) { grants[uri]?.takeIf { usable(it) } }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val item = lookup(uri)?.item ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(cols, 1).apply {
            addRow(cols.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> item.name
                    OpenableColumns.SIZE -> item.size
                    else -> null
                }
            })
        }
    }
    override fun getType(uri: Uri): String? {
        val item = lookup(uri)?.item ?: return null
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(Kind.ext(item.name)) ?: "application/octet-stream"
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val app = context?.applicationContext ?: throw FileNotFoundException()
        val g = lookup(uri) ?: throw FileNotFoundException()
        if (mode != "r") throw FileNotFoundException()
        val callback = object : ProxyFileDescriptorCallback() {
            private fun valid() {
                if (lookup(uri) !== g) throw ErrnoException("expired", OsConstants.EACCES)
            }
            override fun onGetSize(): Long { valid(); return g.item.size }
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int = synchronized(grants) {
                valid()
                if (offset < 0) throw ErrnoException("read", OsConstants.EINVAL)
                if (offset >= g.item.size) return@synchronized 0
                try {
                    val r = g.reader ?: Vault.reader(app, g.item).also { g.reader = it }
                    var used = 0
                    val count = minOf(size.toLong(), g.item.size - offset).toInt()
                    while (used < count) {
                        val n = r.read(offset + used, data, used, count - used)
                        if (n <= 0) throw FileNotFoundException()
                        used += n
                    }
                    valid()
                    used
                } catch (_: Exception) {
                    data.fill(0)
                    throw ErrnoException("read", OsConstants.EIO)
                }
            }
            override fun onRelease() { synchronized(grants) { if (--g.opens <= 0) g.close() } }
        }
        synchronized(grants) {
            if (lookup(uri) !== g) throw FileNotFoundException()
            g.opens++
        }
        return try {
            app.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY, callback, worker)
        } catch (_: Exception) { callback.onRelease(); throw FileNotFoundException() }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
