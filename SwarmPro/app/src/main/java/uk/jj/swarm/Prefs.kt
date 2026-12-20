// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/** All app settings. Plain SharedPreferences; [theme] and [tick] are observable. */
object Prefs {
    private lateinit var sp: SharedPreferences
    val theme = MutableStateFlow(0)          // 0 light, 1 dark, 2 system
    val tick = MutableStateFlow(0)           // bumps whenever any setting changes

    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        // Swarm Pro 1.2: settings are kept encrypted (see SecurePrefs).
        sp = uk.jj.swarm.secure.SecurePrefs.open(ctx, "swarm")
        theme.value = sp.getInt("theme", 0)
    }

    private fun put(block: SharedPreferences.Editor.() -> Unit) {
        sp.edit().apply(block).apply(); tick.value++
    }

    fun getB(k: String, d: Boolean) = sp.getBoolean(k, d)
    fun getI(k: String, d: Int) = sp.getInt(k, d)
    fun getS(k: String, d: String) = sp.getString(k, d) ?: d
    fun getF(k: String, d: Float) = sp.getFloat(k, d)
    fun setB(k: String, v: Boolean) = put { putBoolean(k, v) }
    fun setI(k: String, v: Int) { put { putInt(k, v) }; if (k == "theme") theme.value = v }
    fun setS(k: String, v: String) = put { putString(k, v) }
    fun setF(k: String, v: Float) = put { putFloat(k, v) }
    /** Saves without telling the torrent engine that a setting changed (for remembered filters and counters). */
    fun setQuiet(k: String, v: String) { sp.edit().putString(k, v).apply() }
    fun getL(k: String, d: Long) = try { sp.getLong(k, d) } catch (e: ClassCastException) { d }
    fun setLQuiet(k: String, v: Long) { sp.edit().putLong(k, v).apply() }
    fun setBQuiet(k: String, v: Boolean) { sp.edit().putBoolean(k, v).apply() }

    // Bandwidth
    val wifiOnly get() = getB("wifiOnly", true)
    val dlLimitKb get() = getI("dlLimitKb", 0)
    val ulLimitKb get() = getI("ulLimitKb", 0)
    val activeLimit get() = getI("activeLimit", 0)
    val maxConnections get() = getI("maxConnections", 200)
    /** Monthly mobile-data limit in MB. 0 is off (the default). Only matters when Wifi Networks Only is off. */
    val dataCapMb get() = getI("dataCapMb", 0)

    // Storage
    val defaultBase: String get() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Swarm Pro").absolutePath
    val baseDir get() = getS("baseDir", defaultBase)
    val autoSort get() = getB("autoSort", true)
    /** Downloads are kept privately inside Swarm (hidden from the gallery and other apps) until added to the gallery. */
    val privateDownloads get() = getB("privateDownloads", true)
    val port get() = getI("port", 0)

    // Behaviour
    val sequentialDefault get() = getB("sequentialDefault", false)
    val addTrackers get() = getB("addTrackers", true)
    val trackers get() = getS("trackers", DEFAULT_TRACKERS)
    val encryption get() = getI("encryption", 1)   // 0 off, 1 prefer, 2 require
    val seedMode get() = getI("seedMode", 1)       // 0 stop, 1 ratio, 2 forever
    val seedRatio get() = getF("seedRatio", 1.0f)
    val seedWifiOnly get() = getB("seedWifiOnly", true)
    /** Stop seeding a finished torrent after this many hours of seeding. 0 is no time limit (the default). */
    val seedHours get() = getI("seedHours", 0)
    val vpnMode get() = getI("vpnMode", 1)         // 0 nothing, 1 warn, 2 strict (block)
    /** Swarm Pro: pause every download and seed the moment a VPN that was on disconnects, and carry on when it's back. */
    val vpnPauseOnDrop get() = getB("vpnPauseOnDrop", true)
    /** Swarm Pro: the "No VPN detected" notice was hidden for good with "Don't show again". */
    val vpnNoticeHidden get() = getB("vpnNoticeHidden", false)
    /** Swarm Pro: torrent traffic only through the VPN's own connection. Optional, off to start with. */
    val vpnBind get() = getB("vpnBind", false)
    /** 1.7: Swarm Pro has seen you use a VPN (one that hides your address), so it waits for it when it starts. */
    val vpnUser get() = getB("vpnUser", false)
    /** 1.7: local discovery and opening a port on the router (UPnP, NAT-PMP). Off to start with; Wi-Fi with no VPN only. */
    val portBoost get() = getB("portBoost", false)
    /** 1.7: the notice before a torrent's details are fetched without a VPN was hidden with "Don't show this again". */
    val peekNoticeOff get() = getB("peekNoticeOff", false)
    /** Swarm Pro: optional SOCKS5 proxy. */
    val proxyOn get() = getB("proxyOn", false)
    val proxyHost get() = getS("proxyHost", "")
    val proxyPort get() = getS("proxyPort", "1080").trim().toIntOrNull() ?: 0
    val proxyUser get() = getS("proxyUser", "")
    val proxyPass get() = getS("proxyPass", "")
    /** Swarm Pro: app lock with a PIN, and fingerprint if the phone has one. */
    val lockOn get() = getB("lockOn", false)
    val lockBio get() = getB("lockBio", true)
    /** 1.4: when finished private downloads are sealed into the vault. 0 as soon as they finish, 1 after seeding ends, 2 off. See AutoSeal. */
    val autoSeal get() = getI("autoSeal", 0)
    /** Swarm Pro: a second set of speed limits, by schedule or by hand. Optional, off to start with. */
    val altOn get() = getB("altOn", false)
    val altDlKb get() = getI("altDlKb", 512)
    val altUlKb get() = getI("altUlKb", 128)
    val altSched get() = getB("altSched", false)
    val altStart get() = getI("altStart", 7)
    val altEnd get() = getI("altEnd", 23)
    val altNow get() = getB("altNow", false)
    /** Swarm Pro: pause downloads when the phone has less than this free (MB). 0 is off. */
    val minFreeMb get() = getI("minFreeMb", 1024)
    /** Swarm Pro: .torrent files saved into this folder are added by themselves. */
    val watchOn get() = getB("watchOn", false)
    val watchDir get() = getS("watchDir", File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Torrents").absolutePath)
    /** Swarm Pro: take a torrent off the list once it has finished seeding (files kept). */
    val autoRemove get() = getB("autoRemove", false)
    val safety get() = getB("safety", true)
    val adultFilter get() = getB("adultFilter", true)

    // Power / schedule
    val autoShutdown get() = getB("autoShutdown", false)
    val batterySaver get() = getI("batterySaver", 0) // 0 off, else pause below this %
    val schedOn get() = getB("schedOn", false)
    val schedStart get() = getI("schedStart", 1)
    val schedEnd get() = getI("schedEnd", 7)
    val chargingOnly get() = getB("chargingOnly", false)

    // DHT crawler: 0 off, 1 charging + Wi-Fi and while open, 2 only while open, 3 always
    val crawlMode get() = getI("crawlMode", 1)
    val indexMax get() = getI("indexMax", 300_000)
    /** How many DHT nodes the crawler keeps in touch with, as a step on the slider (see [Dht.levels]). 2 (Normal) is the amount used before the slider. */
    val dhtLevel get() = getI("dhtLevel", 2).coerceIn(0, Dht.levels.size - 1)

    // Translation of Russian, Chinese and Japanese titles (off until switched on)
    val translate get() = getB("translate", false)

    // Players
    val bgVideo get() = getB("bgVideo", false)
    val resumeMusic get() = getB("resumeMusic", true)

    val onboarded get() = getB("onboarded", false)
    val blocklistUrl get() = getS("blocklistUrl", "")

    /** Steps on the speed-limit sliders, in KB/s. 0 is no limit and sits at the right-hand end. */
    val speedSteps = intArrayOf(50, 100, 250, 500, 750, 1024, 2048, 3072, 5120, 7680, 10240, 15360, 20480, 30720, 51200, 0)

    fun speedStepOf(kb: Int): Int {
        if (kb <= 0) return speedSteps.size - 1
        var best = 0
        for (i in 0 until speedSteps.size - 1) if (kotlin.math.abs(speedSteps[i] - kb) < kotlin.math.abs(speedSteps[best] - kb)) best = i
        return best
    }

    const val DEFAULT_TRACKERS ="""udp://tracker.opentrackr.org:1337/announce
udp://open.stealth.si:80/announce
udp://tracker.torrent.eu.org:451/announce
udp://open.tracker.cl:1337/announce
udp://open.demonii.com:1337/announce
udp://exodus.desync.com:6969/announce
udp://explodie.org:6969/announce"""

    fun trackerList(): List<String> = trackers.lines().map { it.trim() }.filter { it.startsWith("udp://") || it.startsWith("http") }

    /** Everything, for export. */
    fun all(): Map<String, *> = sp.all
    fun importAll(m: Map<String, Any?>) {
        put {
            for ((k, v) in m) when (v) {
                is Boolean -> putBoolean(k, v)
                is Int -> putInt(k, v)
                is Long -> putInt(k, v.toInt())
                is Double -> putFloat(k, v.toFloat())
                is Float -> putFloat(k, v)
                is String -> putString(k, v)
            }
        }
        theme.value = sp.getInt("theme", 0)
    }
}

/**
 * The steps on the "DHT nodes" slider. More nodes means the crawler samples more of the DHT, so the index grows
 * faster, at the cost of more data, more battery and a busier phone.
 *  - [nodes]: how many DHT nodes the crawler keeps on its list to ask (it learns them from the nodes it asks)
 *  - [perSecond]: how many nodes it asks for samples each second
 *  - [fetchers]: how many torrents' details it fetches at once
 *  - [dhtKb]: the DHT's own upload cap, KB/s
 */
object Dht {
    data class Level(val nodes: Int, val perSecond: Int, val fetchers: Int, val dhtKb: Int, val name: String)
    val levels = listOf(
        Level(300, 6, 6, 20, "Light"),
        Level(1_000, 16, 16, 30, "Low"),
        Level(1_500, 24, 24, 40, "Normal"),
        Level(5_000, 48, 32, 80, "More"),
        Level(15_000, 96, 40, 160, "Lots"),
        Level(40_000, 160, 48, 300, "Maximum"),
    )
    val now: Level get() = levels[Prefs.dhtLevel]
    val maxFetchers: Int get() = levels.maxOf { it.fetchers }

    /** Well-known starting points on the DHT. More than libtorrent's default list, so it joins faster and wider. */
    const val BOOTSTRAP = "router.bittorrent.com:6881,router.utorrent.com:6881,dht.transmissionbt.com:6881,dht.libtorrent.org:25401,dht.aelitis.com:6881,router.bitcomet.com:6881"
}
