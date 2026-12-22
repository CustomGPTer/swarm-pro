// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.content.Context
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.Vault
import uk.jj.swarm.secure.PrivateDisk
import java.io.File

/**
 * Swarm Pro 1.2: what the Seal, Copy out and Move out buttons do.
 *
 * Private downloads stay in Swarm Pro's own storage and open only inside Swarm Pro. Sealing one encrypts it into the
 * vault and deletes the plain copy; a sealed file stops seeding, because the torrent can't share from encrypted files.
 * Copy out puts a normal copy in the gallery (Movies, Music, Pictures or Download) and keeps Swarm Pro's copy.
 * Move out puts it in the gallery and removes it from Swarm Pro.
 */
object VaultActions {
    /** The vault needs the app lock: its PIN is the vault's key. */
    fun canSeal(): Boolean = Prefs.lockOn && Keyring.unlocked

    /** Seals a downloaded file into the vault, then deletes the plain copy (and stops the torrent sharing it). */
    fun seal(ctx: Context, file: File, hash: String?, index: Int, progress: (Long) -> Unit = {}): String? {
        if (!canSeal()) return "Turn on App lock in Settings first. The vault uses its PIN or password as the key."
        if (!file.isFile) return "This file has not finished downloading"
        val free = try { ctx.filesDir.usableSpace.takeIf { it > 0 } ?: Long.MAX_VALUE } catch (e: Exception) { Long.MAX_VALUE }   // 0 means the phone didn't say
        if (free < file.length() + 64L * 1024 * 1024) return "Not enough free space to seal it: sealing needs room for a second copy (${Fmt.size(file.length())}) while it works."
        val torrent = hash?.let { h -> Engine.registry().firstOrNull { it.hash == h }?.name } ?: ""
        return try {
            Vault.add(ctx, file, torrent, progress, hash ?: "", if (hash != null) index else -1)
            firstSealed()
            val left = if (hash != null && index >= 0) Engine.deleteFile(hash, index, "sealed") else Store.wipe(ctx, listOf(file))
            if (left.isEmpty() && !file.exists()) null else "Sealed into the vault. Original file cleanup could not be verified. Check your downloads."
        } catch (_: Exception) { "Sealing or cleanup failed. Check both your downloads and the vault." }
    }

    /** Why a copy or move to the gallery failed, in plain words. */
    fun outFailed(): String = "Could not verify the transfer. Check the original and Gallery before retrying. Check available storage and file access."

    /** A normal copy in the gallery; Swarm Pro keeps its own. */
    fun copyOut(ctx: Context, file: File): File? = try {
        SafeExport.write(ctx, Store.galleryDir(file.name), file.name, file.length()) { out ->
            PrivateDisk.input(file).use { input -> input.copyTo(out, 1024 * 1024) }
        }.also { Store.scan(ctx, listOf(it.absolutePath)) }
    } catch (e: Exception) { null }

    /** Into the gallery and out of Swarm Pro. Moving a private file ends its participation in the transfer. */
    fun moveOut(ctx: Context, file: File, hash: String?, index: Int): File? =
        if (hash != null && index >= 0) Engine.toGallery(hash, index)
        else Store.freeName(Store.galleryDir(file.name).apply { mkdirs() }, file.name).takeIf { Store.moveLoose(ctx, file, it) }?.also { Store.scan(ctx, listOf(it.absolutePath)) }

    fun vaultCopyOut(ctx: Context, item: Vault.Item, progress: (Long) -> Unit = {}): File? = try {
        Vault.export(ctx, item, Store.galleryDir(item.name), progress).also { Store.scan(ctx, listOf(it.absolutePath)) }
    } catch (e: Exception) { null }

    data class Move(val exported: File?, val removed: Boolean)

    fun moveVerified(ctx: Context, item: Vault.Item, progress: (Long) -> Unit = {}): Move {
        val f = vaultCopyOut(ctx, item, progress) ?: return Move(null, false)
        return Move(f, deleteItem(ctx, item, torrentOf(item)) {})
    }

    fun vaultMoveOut(ctx: Context, item: Vault.Item, progress: (Long) -> Unit = {}): File? =
        moveVerified(ctx, item, progress).let { if (it.removed) it.exported else null }

    private fun deleteItem(ctx: Context, item: Vault.Item, origin: String?, progress: (Long) -> Unit): Boolean = try {
        val position = "vault:" + item.id
        uk.jj.swarm.secure.ExpiringShareProvider.revokeItem(ctx, item.id)
        uk.jj.swarm.play.PlayerActivity.revokePaths(listOf(position))
        val db = Db.get(ctx)
        // Remove the identifying records while the item is still available.
        // An interrupted vault deletion can then be retried by id alone.
        val forgotten = db.store.forgetRecords(listOf(position), item.hash.ifEmpty { origin.orEmpty() }, item.torrent)
        val deleted = Vault.remove(ctx, item, wipeBody = true, progress = progress)
        Store.purgeMedia(setOf(position))
        deleted && forgotten && (origin == null || item.index < 0 || db.markGone(origin, item.index, "deleted"))
    } catch (_: Exception) { false }

    // ---- 1.6: many vault files at once (long-press in the vault)

    /** The first time anything is sealed, a one-time notice says where it went ([uk.jj.swarm.ui.SealNoticeHost]). */
    fun firstSealed() { if (!Prefs.getB("sealNoticeSeen", false)) Ui.sealNotice.value = true }

    /** What a bulk job did, for the message afterwards. */
    data class Bulk(val ok: Int, val failed: Int, val torrentsRemoved: Int = 0, val torrentsKept: Int = 0, val copiedOnly: Int = 0)

    /** Which torrent on the list a sealed file came from: its hash, or, for files sealed before 1.6, the one torrent with its name. */
    fun torrentOf(item: Vault.Item): String? {
        val reg = try { Engine.registry() } catch (t: Throwable) { return null }   // the engine isn't running
        if (item.hash.isNotEmpty()) return item.hash.takeIf { h -> reg.any { it.hash == h } }
        if (item.torrent.isEmpty()) return null
        return reg.filter { it.name == item.torrent }.singleOrNull()?.hash
    }

    /**
     * Deletes [items] (see [Vault.remove]), then takes their torrents off the Torrents list to avoid records
     * pointing at files that are gone. A torrent that is still downloading other files is left running, and any other
     * finished files a removed torrent had stay in Swarm Pro. [progress] gets the bytes done across all of them.
     */
    fun deleteMany(ctx: Context, items: List<Vault.Item>, progress: (Long) -> Unit = {}): Bulk {
        var ok = 0; var failed = 0; var before = 0L
        val torrents = LinkedHashSet<String>()
        val failedOrigins = HashSet<String>()
        for (it in items) {
            val origin = torrentOf(it)
            if (deleteItem(ctx, it, origin) { n -> progress(before + n) }) {
                if (origin != null) torrents += origin
                ok++
            } else {
                if (origin != null) failedOrigins += origin
                failed++
            }
            before += it.size; progress(before)
        }
        var removed = 0; var kept = 0
        for (h in torrents) {
            if (h in failedOrigins) continue
            val row = Engine.registry().firstOrNull { it.hash == h } ?: continue
            if (row.completed) { Engine.remove(h, false); removed++ } else kept++
        }
        return Bulk(ok, failed, removed, kept)
    }

    /** Moves [items] out of the vault into the gallery, one at a time. */
    fun moveOutMany(ctx: Context, items: List<Vault.Item>, progress: (Long) -> Unit = {}): Pair<Bulk, File?> {
        var ok = 0; var failed = 0; var before = 0L; var last: File? = null; var copiedOnly = 0
        for (it in items) {
            val result = moveVerified(ctx, it) { n -> progress(before + n) }
            if (result.removed) { ok++; last = result.exported }
            else { failed++; if (result.exported != null) copiedOnly++ }
            before += it.size; progress(before)
        }
        return Bulk(ok, failed, copiedOnly = copiedOnly) to last
    }

    /** Sorts [items] into vault folder [folder] ("" for no folder). */
    fun toFolder(ctx: Context, items: List<Vault.Item>, folder: String): Bulk {
        var ok = 0; var failed = 0
        for (it in items) if (Vault.setFolder(ctx, it, folder)) ok++ else failed++
        return Bulk(ok, failed)
    }

    /** The recipient reads directly from the vault under an expiring grant. */
    fun shareMany(ctx: Context, items: List<Vault.Item>, progress: (Long) -> Unit = {}): String? {
        if (!canSeal() || items.isEmpty()) return "Unlock Swarm Pro first."
        clearShared(ctx)
        val uris = ArrayList<android.net.Uri>(); var before = 0L
        try {
            for (item in items) {
                uris += uk.jj.swarm.secure.ExpiringShareProvider.mint(ctx, item)
                before += item.size; progress(before)
            }
        } catch (_: Exception) { clearShared(ctx); return "Unlock Swarm Pro and try again." }
        val mimes = items.map { android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(Kind.ext(it.name)) ?: "*/*" }.distinct()
        val type = mimes.singleOrNull() ?: mimes.map { it.substringBefore('/') }.distinct().singleOrNull()?.let { "$it/*" } ?: "*/*"
        val send = if (uris.size == 1) android.content.Intent(android.content.Intent.ACTION_SEND).putExtra(android.content.Intent.EXTRA_STREAM, uris[0])
            else android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, uris)
        send.setType(type).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newUri(ctx.contentResolver, "Shared file", uris.first()).apply {
            for (u in uris.drop(1)) addItem(android.content.ClipData.Item(u))
        }
        return try { ctx.startActivity(android.content.Intent.createChooser(send, "Share").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); null }
            catch (e: Exception) { clearShared(ctx); "No app here can receive these files." }
    }

    /** Revoke every grant and remove any legacy plaintext copies. */
    fun clearShared(ctx: Context): Boolean {
        uk.jj.swarm.secure.ExpiringShareProvider.revoke(ctx)
        return try {
            val dirs = listOfNotNull(File(ctx.applicationContext.cacheDir, "share"),
                ctx.applicationContext.getExternalFilesDir(null)?.let { File(it, ".share") })
            dirs.map { !it.exists() || it.deleteRecursively() }.all { it }
        } catch (_: Throwable) { false }
    }

    /** Where a file went, in plain words: "Movies/Swarm Pro". */
    fun where(f: File): String = f.parentFile?.let { "${it.parentFile?.name}/${it.name}" } ?: "your gallery"
}
