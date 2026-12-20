// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.content.Context
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.Vault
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
            if (left.isEmpty()) null else "Sealed into the vault, but the plain copy couldn't be deleted. Delete it in your Files app."
        } catch (e: Exception) { "Couldn't seal it: ${e.message ?: "please try again"}. The original is untouched." }
    }

    /** Why a copy or move to the gallery failed, in plain words. */
    fun outFailed(): String = if (!hasAllFiles()) "Swarm Pro needs All files access to put files in your gallery. Turn it on in Settings, Others, File access."
        else "That didn't work. Check there's enough free space and try again."

    /** A normal copy in the gallery; Swarm Pro keeps its own. */
    fun copyOut(ctx: Context, file: File): File? = try {
        val to = Store.freeName(Store.galleryDir(file.name).apply { mkdirs() }, file.name)
        val part = File(to.parentFile, ".${to.name}.swarm-part")
        file.inputStream().use { i -> part.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
        if (part.length() != file.length() || !part.renameTo(to)) { part.delete(); null } else { Store.scan(ctx, listOf(to.absolutePath)); to }
    } catch (e: Exception) { null }

    /** Into the gallery and out of Swarm Pro. A torrent's file keeps seeding from its new place. */
    fun moveOut(ctx: Context, file: File, hash: String?, index: Int): File? =
        if (hash != null && index >= 0) Engine.toGallery(hash, index)
        else Store.freeName(Store.galleryDir(file.name).apply { mkdirs() }, file.name).takeIf { Store.moveLoose(ctx, file, it) }?.also { Store.scan(ctx, listOf(it.absolutePath)) }

    fun vaultCopyOut(ctx: Context, item: Vault.Item, progress: (Long) -> Unit = {}): File? = try {
        Vault.export(ctx, item, Store.galleryDir(item.name), progress).also { Store.scan(ctx, listOf(it.absolutePath)) }
    } catch (e: Exception) { null }

    fun vaultMoveOut(ctx: Context, item: Vault.Item, progress: (Long) -> Unit = {}): File? {
        val f = vaultCopyOut(ctx, item, progress) ?: return null
        Vault.remove(ctx, item)
        return f
    }

    // ---- 1.6: many vault files at once (long-press in the vault)

    /** The first time anything is sealed, a one-time notice says where it went ([uk.jj.swarm.ui.SealNoticeHost]). */
    fun firstSealed() { if (!Prefs.getB("sealNoticeSeen", false)) Ui.sealNotice.value = true }

    /** What a bulk job did, for the message afterwards. */
    data class Bulk(val ok: Int, val failed: Int, val torrentsRemoved: Int = 0, val torrentsKept: Int = 0)

    /** Which torrent on the list a sealed file came from: its hash, or, for files sealed before 1.6, the one torrent with its name. */
    fun torrentOf(item: Vault.Item): String? {
        val reg = try { Engine.registry() } catch (t: Throwable) { return null }   // the engine isn't running
        if (item.hash.isNotEmpty()) return item.hash.takeIf { h -> reg.any { it.hash == h } }
        if (item.torrent.isEmpty()) return null
        return reg.filter { it.name == item.torrent }.singleOrNull()?.hash
    }

    /**
     * Deletes [items] for good (see [Vault.remove]), then takes their torrents off the Torrents list so nothing is left
     * pointing at files that are gone. A torrent that is still downloading other files is left running, and any other
     * finished files a removed torrent had stay in Swarm Pro. [progress] gets the bytes done across all of them.
     */
    fun deleteMany(ctx: Context, items: List<Vault.Item>, progress: (Long) -> Unit = {}): Bulk {
        var ok = 0; var failed = 0; var before = 0L
        val torrents = LinkedHashSet<String>()
        for (it in items) {
            torrentOf(it)?.let { h -> torrents += h; if (it.index >= 0) try { Db.get(ctx).markGone(h, it.index, "deleted") } catch (e: Throwable) { } }
            if (Vault.remove(ctx, it, wipeBody = true) { n -> progress(before + n) }) ok++ else failed++
            before += it.size; progress(before)
        }
        var removed = 0; var kept = 0
        for (h in torrents) {
            val row = Engine.registry().firstOrNull { it.hash == h } ?: continue
            if (row.completed) { Engine.remove(h, false); removed++ } else kept++
        }
        return Bulk(ok, failed, removed, kept)
    }

    /** Moves [items] out of the vault into the gallery, one at a time. */
    fun moveOutMany(ctx: Context, items: List<Vault.Item>, progress: (Long) -> Unit = {}): Pair<Bulk, File?> {
        var ok = 0; var failed = 0; var before = 0L; var last: File? = null
        for (it in items) {
            val f = vaultMoveOut(ctx, it) { n -> progress(before + n) }
            if (f != null) { ok++; last = f } else failed++
            before += it.size; progress(before)
        }
        return Bulk(ok, failed) to last
    }

    /** Sorts [items] into vault folder [folder] ("" for no folder). */
    fun toFolder(ctx: Context, items: List<Vault.Item>, folder: String): Bulk {
        var ok = 0; var failed = 0
        for (it in items) if (Vault.setFolder(ctx, it, folder)) ok++ else failed++
        return Bulk(ok, failed)
    }

    /**
     * Shares [items] with another app. They are opened into a short-lived folder in Swarm Pro's own storage that is
     * emptied 30 minutes later, when you come back to Swarm Pro, or when it next starts ([clearShared]); the sealed
     * copies stay in the vault.
     */
    fun shareMany(ctx: Context, items: List<Vault.Item>, progress: (Long) -> Unit = {}): String? {
        val dir = shareDir(ctx) ?: return "Couldn't get them ready to share."
        clearShared(ctx)
        val need = items.sumOf { it.size }
        val free = try { dir.usableSpace.takeIf { it > 0 } ?: Long.MAX_VALUE } catch (e: Exception) { Long.MAX_VALUE }
        if (free < need + 64L * 1024 * 1024) return "Not enough free space to share them: sharing needs room for a copy (${Fmt.size(need)})."
        val uris = ArrayList<android.net.Uri>(); var before = 0L
        try {
            for (it in items) {
                val f = Vault.export(ctx, it, dir) { n -> progress(before + n) }
                before += it.size
                uris += androidx.core.content.FileProvider.getUriForFile(ctx, BuildConfig.APPLICATION_ID + ".files", f)
            }
        } catch (e: Exception) { clearShared(ctx); return "Couldn't get them ready to share: ${e.message ?: "please try again"}" }
        val mimes = items.map { android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(Kind.ext(it.name)) ?: "*/*" }.distinct()
        val type = mimes.singleOrNull() ?: mimes.map { it.substringBefore('/') }.distinct().singleOrNull()?.let { "$it/*" } ?: "*/*"
        val send = if (uris.size == 1) android.content.Intent(android.content.Intent.ACTION_SEND).putExtra(android.content.Intent.EXTRA_STREAM, uris[0])
            else android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, uris)
        send.setType(type).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val app = ctx.applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ Thread { clearShared(app) }.start() }, 30 * 60_000L)
        return try { ctx.startActivity(android.content.Intent.createChooser(send, "Share").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); null }
            catch (e: Exception) { clearShared(ctx); "No app here can receive these files." }
    }

    /**
     * 1.7: the copies opened for sharing are made in Swarm Pro's internal cache, which other apps and a computer
     * plugged in by USB can't see. (Up to 1.6 they were in Android/data/uk.jj.swarmpro/files/.share.)
     */
    private fun shareDir(ctx: Context): File? = File(ctx.applicationContext.cacheDir, "share").apply { mkdirs() }

    /** Empties the sharing folder (see [shareMany]), and the old one in Android/data that 1.6 used. */
    fun clearShared(ctx: Context) {
        try { shareDir(ctx)?.listFiles()?.forEach { it.deleteRecursively() } } catch (e: Throwable) { }
        try { ctx.applicationContext.getExternalFilesDir(null)?.let { File(it, ".share") }?.takeIf { it.exists() }?.deleteRecursively() } catch (e: Throwable) { }
    }

    /** Where a file went, in plain words: "Movies/Swarm Pro". */
    fun where(f: File): String = f.parentFile?.let { "${it.parentFile?.name}/${it.name}" } ?: "your gallery"
}
