// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Swarm Pro 1.2: settings kept encrypted with [DataKey] instead of in Android's plain settings file (which held things
 * like the proxy password, the download folder and the watch folder). Works like SharedPreferences: everything is in
 * memory, and each change is written whole, on a background thread for apply() and at once for commit().
 * The first time 1.2 runs, the old plain settings are copied in and the plain file is deleted.
 */
class SecurePrefs private constructor(private val ctx: Context, private val file: File) : SharedPreferences {
    private val map = HashMap<String, Any>()
    private val listeners = CopyOnWriteArrayList<SharedPreferences.OnSharedPreferenceChangeListener>()
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "swarm-settings").apply { isDaemon = true } }

    companion object {
        private const val AAD = "swarmpro-settings-v1"

        private val invalid = MutableStateFlow(false)
        val recovery = invalid.asStateFlow()
        val recoveryRequired get() = invalid.value
        private val review = MutableStateFlow(false)
        val postEraseReview = review.asStateFlow()
        @Volatile private var current: SecurePrefs? = null
        private val clearing = MutableStateFlow(false)
        val erasing = clearing.asStateFlow()
        private val closeBrowser = MutableStateFlow(false)
        val restartForBrowser = closeBrowser.asStateFlow()
        val inErasure get() = clearing.value
        val networkBlocked get() = inErasure || recoveryRequired || review.value

        /** Stop outstanding work and show recovery without replacing unreadable data. */
        fun requireRecovery() { invalid.value = true }
        private fun marker(ctx: Context) = File(ctx.filesDir, "secure/erase-pending")
        fun erasurePending(ctx: Context) = marker(ctx).isFile
        @Synchronized fun reserveErasure(): Boolean {
            if (networkBlocked || current == null) return false
            clearing.value = true
            return true
        }
        fun beginErasure(ctx: Context) {
            clearing.value = true
            review.value = true
            Crypto.atomicWrite(marker(ctx), byteArrayOf(1))
        }

        /** A failed write cannot publish a successful PIN change, wipe, or policy change. */
        fun persist(change: SharedPreferences.Editor.() -> Unit): Boolean {
            val p = current ?: return false
            return p.edit().apply(change).commit()
        }
        /** 1.9.7: writes the settings again under the data key in use now, and checks they open with that key alone. */
        fun renew(): Boolean {
            val p = current ?: return false
            return p.writeNow() && DataKey.current(p.ctx, p.file.readBytes(), AAD)
        }
        /** [last] runs once the settings hold nothing private, and before the erase counts as finished. */
        fun finishErasure(ctx: Context, browserPending: Boolean = false, last: () -> Unit = {}) {
            val p = checkNotNull(current)
            check(inErasure && erasurePending(ctx))
            // Preserve the user's restrictive network choices. Remove all private endpoints
            // and secrets. An enabled proxy stays enabled and blocked until reconfigured.
            val keep = setOf("initialLockRequired", "vpnMode", "vpnBind", "vpnPauseOnDrop", "vpnUser",
                "vpnHold", "vpnHoldWait", "wifiOnly", "proxyOn", "encryption", "theme")
            check(p.editor(erasureChange = true).apply {
                for (key in p.all.keys) if (key !in keep) remove(key)
                putBoolean("postEraseReview", true)
            }.commit())
            check(p.all.keys.all { it in keep || it == "postEraseReview" })
            check(p.getBoolean("postEraseReview", false))
            last()
            if (browserPending) {
                // Keep the durable erase marker. The next clean process will finish
                // the browser profile sweep before any browsing, setup or transfer.
                closeBrowser.value = true
                return
            }
            check(marker(ctx).delete())
            closeBrowser.value = false
            clearing.value = false
        }
        fun completeReview(): Boolean {
            if (!review.value || inErasure || recoveryRequired) return false
            val p = current ?: return false
            if (!p.editor(erasureChange = true).remove("postEraseReview").commit()) return false
            review.value = false
            return true
        }

        @Synchronized fun open(ctx: Context, name: String): SecurePrefs {
            val app = ctx.applicationContext
            val main = name == "swarm"
            val previous = if (main) current else null
            // Reopening the same store must keep Prefs and checked writes on one instance.
            // A read failure stays latched for the entire lifetime of that application.
            val p = previous?.takeIf { it.ctx === app }
                ?: SecurePrefs(app, File(app.filesDir, "secure/$name.settings"))
            if (main && p !== previous) {
                if (previous != null) {
                    synchronized(previous) {
                        previous.failed = true
                        previous.writer.shutdown()
                    }
                    clearing.value = false
                    closeBrowser.value = false
                    review.value = false
                    invalid.value = false
                }
                current = p
            }
            synchronized(p) {
                if (p.failed) return p
                p.readSettings(main)
            }
            return p
        }
    }

    private fun readSettings(main: Boolean) {
        val app = ctx
        val name = file.name.removeSuffix(".settings")
        try {
            if (file.exists()) {
                load()
            } else {
                // A missing file on an established install is not permission to use defaults.
                if (main) {
                    val dir = file.parentFile!!
                    check(!File(dir, "identity").exists() && !File(dir, "private.dat").exists()
                        && !File(dir, "private-locked.dat").exists() && !File(dir, "swarm.initialised").exists()
                        && !File(dir, "data.key").exists() && !erasurePending(app)
                        && File(app.filesDir, "vault").listFiles().isNullOrEmpty())
                }
                val old = app.getSharedPreferences(name, Context.MODE_PRIVATE)
                val all = old.all
                synchronized(map) { for ((k, v) in all) if (v != null) map[k] = v }
                // A real first creation has neither a settings file nor legacy preferences.
                // Existing encrypted installs never enter this branch, even with App lock off.
                if (main && all.isEmpty()) synchronized(map) { map["initialLockRequired"] = true }
                check(writeNow())
                if (all.isNotEmpty()) {
                    check(old.edit().clear().commit())
                    app.deleteSharedPreferences(name)
                }
            }
            if (main) {
                val initialised = File(file.parentFile, "swarm.initialised")
                if (!initialised.exists()) Crypto.atomicWrite(initialised, byteArrayOf(1))
                clearing.value = erasurePending(app)
                review.value = inErasure || getBoolean("postEraseReview", false)
                val identity = File(file.parentFile, "identity").isFile
                val legacy = !getString("lockHash", "").isNullOrEmpty()
                if (!inErasure) {
                    // A process death between the atomic identity write and the settings
                    // commit must resume at the lock screen, never create a second identity.
                    if (identity && !getBoolean("lockOn", false) && getBoolean("startingLock", false)) {
                        val type = getString("lockType", "")
                        val length = getInt("lockLen", -1)
                        check((type == "pin" && length in 4..12) || (type == "password" && length == 0))
                        check(edit().putBoolean("lockOn", true).putBoolean("initialLockComplete", true)
                            .remove("startingLock").commit())
                    }
                    check(getBoolean("lockOn", false) == (identity || legacy))
                    check(identity || File(app.filesDir, "vault").listFiles().isNullOrEmpty())
                }
            }
        } catch (_: Exception) {
            failed = true
            if (main) requireRecovery()
        }
    }

    @Volatile private var failed = false
    private fun load() {
        val clear = DataKey.open(ctx, file.readBytes(), AAD)
        val o = try { JSONObject(String(clear, Charsets.UTF_8)) } finally { clear.fill(0) }
        val loaded = HashMap<String, Any>()
        for (k in o.keys()) {
            val e = o.getJSONObject(k)
            loaded[k] = when (e.getString("t")) {
                "b" -> e.getBoolean("v"); "i" -> e.getInt("v"); "l" -> e.getLong("v"); "f" -> e.getDouble("v").toFloat()
                "ss" -> e.getJSONArray("v").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
                "s" -> e.getString("v")
                else -> error("Unknown preference format")
            }
        }
        synchronized(map) { map.clear(); map.putAll(loaded) }
    }

    private fun bytes(): ByteArray = synchronized(map) {
        val o = JSONObject()
        for ((k, v) in map) o.put(k, when (v) {
            is Boolean -> JSONObject().put("t", "b").put("v", v)
            is Int -> JSONObject().put("t", "i").put("v", v)
            is Long -> JSONObject().put("t", "l").put("v", v)
            is Float -> JSONObject().put("t", "f").put("v", v.toDouble())
            is Set<*> -> JSONObject().put("t", "ss").put("v", JSONArray(v.map { it.toString() }))
            else -> JSONObject().put("t", "s").put("v", v.toString())
        })
        o.toString().toByteArray(Charsets.UTF_8)
    }

    @Synchronized private fun writeNow(): Boolean {
        if (failed || (this === current && recoveryRequired)) return false
        return try {
            val clear = bytes()
            try {
                val sealed = Crypto.gcmEncrypt(clear, DataKey.get(ctx), AAD)
                Crypto.atomicWrite(file, sealed)
                check(file.readBytes().contentEquals(sealed))
            } finally { clear.fill(0) }
            true
        } catch (_: Exception) {
            failed = true
            if (this === current) requireRecovery()
            false
        }
    }

    override fun getAll(): MutableMap<String, *> = synchronized(map) { HashMap(map) }
    override fun getString(key: String, defValue: String?): String? = synchronized(map) { map[key] as? String ?: defValue }
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = synchronized(map) { (map[key] as? Set<String>)?.toMutableSet() ?: defValues }
    override fun getInt(key: String, defValue: Int): Int = synchronized(map) { when (val v = map[key]) { null -> defValue; is Int -> v; else -> throw ClassCastException("$key is not an Int") } }
    override fun getLong(key: String, defValue: Long): Long = synchronized(map) { when (val v = map[key]) { null -> defValue; is Long -> v; else -> throw ClassCastException("$key is not a Long") } }
    override fun getFloat(key: String, defValue: Float): Float = synchronized(map) { when (val v = map[key]) { null -> defValue; is Float -> v; else -> throw ClassCastException("$key is not a Float") } }
    override fun getBoolean(key: String, defValue: Boolean): Boolean = synchronized(map) { when (val v = map[key]) { null -> defValue; is Boolean -> v; else -> throw ClassCastException("$key is not a Boolean") } }
    override fun contains(key: String): Boolean = synchronized(map) { map.containsKey(key) }
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) { listeners += l }
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) { listeners -= l }

    override fun edit(): SharedPreferences.Editor = editor()

    // Late lifecycle callbacks and queued workers cannot write private state back during
    // a wipe or while the result is waiting to be acknowledged.
    private fun editor(erasureChange: Boolean = false): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val puts = LinkedHashMap<String, Any?>()   // null removes
        private var clear = false
        override fun putString(k: String, v: String?): SharedPreferences.Editor { puts[k] = v; return this }
        override fun putStringSet(k: String, v: MutableSet<String>?): SharedPreferences.Editor { puts[k] = v?.toSet(); return this }
        override fun putInt(k: String, v: Int): SharedPreferences.Editor { puts[k] = v; return this }
        override fun putLong(k: String, v: Long): SharedPreferences.Editor { puts[k] = v; return this }
        override fun putFloat(k: String, v: Float): SharedPreferences.Editor { puts[k] = v; return this }
        override fun putBoolean(k: String, v: Boolean): SharedPreferences.Editor { puts[k] = v; return this }
        override fun remove(k: String): SharedPreferences.Editor { puts[k] = null; return this }
        override fun clear(): SharedPreferences.Editor { clear = true; return this }
        private fun merge(): List<String> {
            val changed = ArrayList<String>()
            synchronized(map) {
                if (clear) { changed += map.keys; map.clear() }
                for ((k, v) in puts) { if (v == null) { if (map.remove(k) != null) changed += k } else if (map.put(k, v) != v) changed += k }
            }
            return changed
        }
        private fun tell(keys: List<String>) { for (k in keys) for (l in listeners) try { l.onSharedPreferenceChanged(this@SecurePrefs, k) } catch (e: Exception) { } }
        override fun commit(): Boolean {
            val c = synchronized(this@SecurePrefs) {
                if (failed || (this@SecurePrefs === current && networkBlocked && !erasureChange)) return false
                synchronized(map) {
                    val old = HashMap(map)
                    val changed = merge()
                    if (!writeNow()) { map.clear(); map.putAll(old); return false }
                    changed
                }
            }
            tell(c)
            return true
        }
        override fun apply() {
            val changes = synchronized(this@SecurePrefs) {
                if (failed || (this@SecurePrefs === current && networkBlocked && !erasureChange)) return
                merge().also { writer.execute { writeNow() } }
            }
            tell(changes)
        }
    }
}
