// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.engine

import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.error_code

/**
 * 1.9.4: the trackers and web links a .torrent file lists. libtorrent 2.1 keeps them beside the file list,
 * not in it, so TorrentInfo.bdecode alone loses them.
 */
internal object TorrentLinks {
    private const val MAX_TRACKERS = 200
    private const val MAX_WEB = 50

    /** Everything a .torrent file says, ready to add. The caller chooses where it is saved. */
    fun params(bytes: ByteArray): AddTorrentParams {
        val ec = error_code()
        val p = AddTorrentParams(add_torrent_params.load_torrent_buffer(Vectors.bytes2byte_vector(bytes), ec))
        check(ec.value() == 0) { ec.message() }
        p.infoHashes = checkNotNull(p.torrentInfo).infoHashes()
        p.setDhtNodes(ArrayList())
        val tiers = tiers(p)
        val kept = p.trackers.indices.filter { usable(p.trackers[it]) }.distinctBy { p.trackers[it] }.take(MAX_TRACKERS)
        set(p, kept.map { p.trackers[it] }, kept.map { tiers[it] })
        return p
    }

    /** Adds [extra] trackers after the torrent's own, in a tier of their own, so both kinds are asked. */
    fun addTrackers(p: AddTorrentParams, extra: List<String>) {
        val own = p.trackers.toList()
        val tiers = tiers(p)
        val more = extra.filter { it !in own }.distinct()
        if (more.isEmpty()) return
        val last = (tiers.maxOrNull() ?: -1) + 1
        set(p, own + more, tiers + more.map { last })
    }

    /** Puts back what earlier versions left out of a saved transfer. Nothing already there is removed. */
    fun putBack(saved: AddTorrentParams, file: AddTorrentParams) {
        val own = file.trackers.toList()
        val have = saved.trackers.toList()
        if (!have.containsAll(own)) {
            val rest = have.filter { it !in own }
            val tiers = tiers(file)
            set(saved, own + rest, tiers + rest.map { (tiers.maxOrNull() ?: -1) + 1 })
        }
        val web = saved.urlSeeds.toList()
        val more = file.urlSeeds.filter { it !in web }
        if (more.isNotEmpty()) saved.urlSeeds = web + more
    }

    /** The web links that may be used. Any that name this phone or the home network are left out. */
    fun webLinks(p: AddTorrentParams): List<String> =
        p.urlSeeds.map { it.trim() }.distinct().filter(HomeNetwork::outside).take(MAX_WEB)

    private fun usable(url: String) = url.length <= 2048 &&
        (url.startsWith("udp://", true) || url.startsWith("http://", true) || url.startsWith("https://", true))

    private fun tiers(p: AddTorrentParams): List<Int> {
        val given = p.trackerTiers.toList()
        return p.trackers.indices.map { given.getOrElse(it) { given.lastOrNull() ?: 0 } }
    }

    private fun set(p: AddTorrentParams, trackers: List<String>, tiers: List<Int>) {
        p.trackers = trackers
        p.trackerTiers = tiers
    }
}
