// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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

        fun open(ctx: Context, name: String): SecurePrefs {
            val app = ctx.applicationContext
            val p = SecurePrefs(app, File(app.filesDir, "secure/$name.settings"))
            if (p.file.isFile && p.load()) { }
            else {
                // Copy in what 1.1.3 and earlier kept in the plain settings file, then remove that file.
                val old = app.getSharedPreferences(name, Context.MODE_PRIVATE)
                val all = old.all
                synchronized(p.map) { for ((k, v) in all) if (v != null) p.map[k] = v }
                // The plain file is removed only once the encrypted one is written.
                if (p.writeNow() && all.isNotEmpty()) {
                    old.edit().clear().commit()
                    try { File(app.applicationInfo.dataDir, "shared_prefs/$name.xml").delete() } catch (e: Exception) { }
                }
            }
            return p
        }
    }

    /** False when the file can't be read (damaged, or the key is gone): it is kept aside and settings start fresh. */
    private fun load(): Boolean {
        val o = try { JSONObject(String(Crypto.gcmDecrypt(file.readBytes(), DataKey.get(ctx), AAD), Charsets.UTF_8)) } catch (e: Exception) {
            android.util.Log.w("SwarmPro", "settings unreadable", e)
            file.renameTo(File(file.parentFile, file.name + ".unreadable-" + System.currentTimeMillis()))
            return false
        }
        synchronized(map) {
            for (k in o.keys()) {
                val e = o.getJSONObject(k)
                map[k] = when (e.getString("t")) {
                    "b" -> e.getBoolean("v"); "i" -> e.getInt("v"); "l" -> e.getLong("v"); "f" -> e.getDouble("v").toFloat()
                    "ss" -> e.getJSONArray("v").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
                    else -> e.getString("v")
                }
            }
        }
        return true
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

    private fun writeNow(): Boolean = try { Crypto.atomicWrite(file, Crypto.gcmEncrypt(bytes(), DataKey.get(ctx), AAD)); true } catch (e: Exception) { android.util.Log.w("SwarmPro", "settings", e); false }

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

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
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
        override fun commit(): Boolean { val c = merge(); writeNow(); tell(c); return true }
        override fun apply() { val c = merge(); writer.execute { writeNow() }; tell(c) }
    }
}
