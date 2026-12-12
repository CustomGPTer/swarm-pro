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
            Vault.add(ctx, file, torrent, progress)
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

    /** Where a file went, in plain words: "Movies/Swarm Pro". */
    fun where(f: File): String = f.parentFile?.let { "${it.parentFile?.name}/${it.name}" } ?: "your gallery"
}
