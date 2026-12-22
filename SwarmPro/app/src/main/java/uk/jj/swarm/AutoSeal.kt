// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.content.Context
import uk.jj.swarm.engine.Engine
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.SealBox
import uk.jj.swarm.secure.SecurePrefs
import uk.jj.swarm.secure.SecureFiles
import org.json.JSONObject
import uk.jj.swarm.secure.Vault
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Swarm Pro 1.4: seals finished private downloads into the vault by itself.
 *
 * A private download is hidden from the gallery, other apps and a computer on USB, but until it is sealed it is an
 * ordinary file in Swarm Pro's own storage: the PIN or password is not what protects it. With the app lock on,
 * auto-seal encrypts each finished private download into the vault and deletes the plain copy. It works while
 * Swarm Pro is locked (see [Vault.addBoxed]); the sealed files appear in the vault at the next unlock.
 *
 * A sealed file can't seed, so there are three settings (Settings, Pro, Seal downloads into the vault):
 *  - As soon as it finishes (the default): the torrent stops sharing when its files are sealed.
 *  - After seeding ends: files stay unsealed until the torrent has finished seeding by the seeding settings.
 *  - Off: nothing is sealed by itself; files stay unsealed until sealed by hand.
 * It only touches downloads kept privately inside Swarm Pro. Files saved to public folders or moved to the gallery
 * were put there on purpose and are left alone.
 */
object AutoSeal {
    const val ON_FINISH = 0
    const val AFTER_SEEDING = 1
    const val OFF = 2
    /** Room kept free beyond the second copy that sealing needs while it works. */
    private const val HEADROOM = 64L * 1024 * 1024
    private const val RETRY_MS = 10 * 60_000L

    val mode: Int get() = Prefs.getI("autoSeal", ON_FINISH).coerceIn(ON_FINISH, OFF)

    /** True when finished private downloads are being sealed by themselves. */
    fun active(ctx: Context): Boolean = try { !SecurePrefs.networkBlocked && Prefs.lockOn && mode != OFF && Keyring.configured && SealBox.ready(ctx) } catch (e: Throwable) { false }

    /** Whether a torrent in this state is ready to be sealed under [mode]. */
    fun due(completed: Boolean, seedDone: Boolean, mode: Int): Boolean = completed && (mode == ON_FINISH || (mode == AFTER_SEEDING && seedDone))

    /** True when [row] is about to be sealed, so nothing else should take it off the list first. */
    fun wants(ctx: Context, row: TRow): Boolean = active(ctx) && due(row.completed, row.seedDone, mode) && Engine.isPrivate(row.hash)

    private val busy: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val retryAt = ConcurrentHashMap<String, Long>()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "swarm-auto-seal").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    @Volatile private var lastSweep = 0L
    @Volatile private var warnedSpace = false

    /** Called by the engine every few seconds with the torrent list. Queues what is due; one file is sealed at a time. */
    fun tick(ctx: Context, rows: List<TRow>) {
        if (!active(ctx)) return
        val now = System.currentTimeMillis(); val m = mode
        for (r in rows) {
            if (!due(r.completed, r.seedDone, m) || r.hash in busy || now < (retryAt[r.hash] ?: 0L)) continue
            if (Engine.isPlaying(r.hash) || !Engine.isPrivate(r.hash)) continue
            busy += r.hash
            worker.execute { try { sealTorrent(ctx, r) } catch (t: Throwable) { retryAt[r.hash] = System.currentTimeMillis() + RETRY_MS; android.util.Log.w("SwarmPro", "auto-seal", t) } finally { busy -= r.hash } }
        }
        if (now - lastSweep > 5 * 60_000L && "#loose" !in busy) {
            lastSweep = now; busy += "#loose"
            worker.execute { try { retryPending(ctx); sealLoose(ctx) } catch (t: Throwable) { android.util.Log.w("SwarmPro", "auto-seal loose", t) } finally { busy -= "#loose" } }
        }
    }

    private fun roomFor(ctx: Context, f: File): Boolean {
        val free = try { ctx.filesDir.usableSpace.takeIf { it > 0 } ?: Long.MAX_VALUE } catch (e: Exception) { Long.MAX_VALUE }
        val ok = free >= f.length() + HEADROOM
        if (!ok && !warnedSpace) { warnedSpace = true; Ui.say("Not enough free space to seal ${f.name} into the vault. It stays unsealed until there is room for a second copy.") }
        if (ok) warnedSpace = false
        return ok
    }

    /** Seals every finished, wanted, private file of one torrent. Sealing the last one takes the torrent off the list. */
    private fun sealTorrent(ctx: Context, row: TRow) {
        val files = Engine.files(row.hash).filter { it.priority != 0 }
        var sealed = 0
        for (f in files) {
            if (!active(ctx)) return
            val file = Engine.filePath(row.hash, f.index) ?: continue
            if (!file.isFile || !Store.isPrivate(ctx, file) || f.done < f.size) continue
            if (Engine.isPlaying(row.hash) || uk.jj.swarm.play.PlayerActivity.isShowing(file.absolutePath)) { retryAt[row.hash] = System.currentTimeMillis() + 60_000L; break }
            if (!roomFor(ctx, file)) { retryAt[row.hash] = System.currentTimeMillis() + RETRY_MS; break }
            if (sealAndClean(ctx, file, row.name, row.hash, f.index)) sealed++
            else { retryAt[row.hash] = System.currentTimeMillis() + RETRY_MS; break }
        }
        finish(ctx, sealed)
    }

    /**
     * Seals finished private files that no torrent on the list owns any more (their torrent was removed and the files
     * kept). Skipped while torrents are still being put back after a start, so a file is never taken from under one.
     */
    private fun sealLoose(ctx: Context) {
        if (!active(ctx) || !Engine.settled()) return
        val owned = HashSet<String>()
        for (r in Engine.registry()) {
            val fs = Engine.allFiles(r.hash)
            if (fs.isEmpty()) return            // a torrent whose files can't be listed yet: can't tell what is loose
            fs.forEach { owned += it.absolutePath }
        }
        val now = System.currentTimeMillis()
        var sealed = 0
        for (root in Store.privateRoots(ctx)) {
            val loose = root.walkTopDown().filter { it.isFile && !it.name.startsWith(".") && !it.name.endsWith(".parts") && !it.name.endsWith(".swarm-part") && it.absolutePath !in owned && now - it.lastModified() > RETRY_MS }.toList()
            for (f in loose) {
                if (!active(ctx) || !Engine.settled()) return
                if (uk.jj.swarm.play.PlayerActivity.isShowing(f.absolutePath) || !roomFor(ctx, f)) continue
                if (sealAndClean(ctx, f, "", "", -1)) sealed++
            }
        }
        finish(ctx, sealed)
    }

    // The worker is serial. Before sealing, record which original we are removing and
    // which verified vault copy belongs to it. Never delete a file that replaced it.
    private fun pending(ctx: Context) = File(ctx.filesDir, "secure/auto-cleanup")
    private fun originalMatches(f: File, o: JSONObject): Boolean =
        f.length() == o.getLong("size") && f.lastModified() == o.getLong("time") &&
            f.canonicalPath == o.getString("path") && fileIdentity(f) == o.getString("identity")
    private fun fileIdentity(f: File): String {
        val a = java.nio.file.Files.readAttributes(f.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
        return a.fileKey()?.toString() ?: a.creationTime().toString()
    }

    private fun processPending(ctx: Context, entry: File): Boolean {
        val o = JSONObject(SecureFiles.readText(ctx, entry))
        val id = entry.nameWithoutExtension
        val dir = Vault.root(ctx)
        val f = File(o.getString("path"))
        if (!f.exists() || !originalMatches(f, o)) { check(entry.delete()); return true }
        if (!File(dir, "$id.data").isFile ||
            !(File(dir, "$id.box").isFile || File(dir, "$id.meta").isFile)) {
            // The last operation did not commit, or the user removed the vault copy.
            check(entry.delete()); return true
        }
        check(Store.privateRoots(ctx).any { f.canonicalPath.startsWith(it.canonicalPath + File.separator) })
        val hash = o.getString("hash")
        val index = o.getInt("index")
        val leftovers = if (hash.isNotEmpty() && Engine.has(hash)) {
            if (Engine.filePath(hash, index)?.canonicalPath != f.canonicalPath) return false
            Engine.deleteFile(hash, index, "sealed")
        } else {
            if (!Engine.settled()) return false
            Store.wipe(ctx, listOf(f))
        }
        if (leftovers.isNotEmpty() || f.exists()) return false
        check(entry.delete())
        return true
    }

    private fun warn() = Ui.say("An unencrypted original may still be in private storage. Swarm Pro will retry removal.")
    private fun retryPending(ctx: Context) {
        for (entry in pending(ctx).listFiles().orEmpty().filter { it.extension == "pending" }) {
            if (!active(ctx) || !Engine.settled()) return
            try { if (!processPending(ctx, entry)) warn() } catch (_: Exception) { warn() }
        }
    }

    private fun sealAndClean(ctx: Context, f: File, title: String, hash: String, index: Int): Boolean {
        val dir = pending(ctx).apply { mkdirs() }
        val path = f.canonicalPath
        for (entry in checkNotNull(dir.listFiles()).filter { it.extension == "pending" }) {
            if (JSONObject(SecureFiles.readText(ctx, entry)).getString("path") == path) {
                val ok = processPending(ctx, entry) && !f.exists()
                if (!ok) warn()
                return ok
            }
        }
        val id = java.util.UUID.randomUUID().toString()
        val entry = File(dir, "$id.pending")
        val state = JSONObject().put("path", path).put("size", f.length()).put("time", f.lastModified())
            .put("hash", hash).put("index", index).put("identity", fileIdentity(f))
        SecureFiles.writeText(ctx, entry, state.toString())
        Vault.addBoxed(ctx, f, title, progress = { check(!SecurePrefs.networkBlocked) }, hash = hash, index = index, id = id)
        val ok = originalMatches(f, state) && processPending(ctx, entry) && !f.exists()
        if (!ok) warn()
        return ok
    }

    /** Wait until any running worker has released its file handles before the erase sweep. */
    fun drainForErase(ctx: Context): Boolean {
        worker.submit { }.get(60, java.util.concurrent.TimeUnit.SECONDS)
        val dir = pending(ctx)
        return !dir.exists() || dir.deleteRecursively()
    }

    private fun finish(ctx: Context, sealed: Int) {
        if (sealed == 0) return
        VaultActions.firstSealed()
        val unlocked = try { Keyring.unlocked } catch (e: Throwable) { false }
        if (unlocked) { try { Vault.adopt(ctx) } catch (e: Throwable) { }; Ui.say(if (sealed == 1) "Sealed 1 file into the vault" else "Sealed $sealed files into the vault") }
    }
}
