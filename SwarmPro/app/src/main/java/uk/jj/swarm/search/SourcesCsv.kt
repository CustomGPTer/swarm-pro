// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.search

import uk.jj.swarm.SourceRow

/**
 * Search sources as a CSV file, so they can be saved and loaded into a new install
 * (Swarm 1.5.4 / Swarm Pro 1.5.1). The same file works in both apps.
 *
 * Columns: name,type,address,api_key,on
 *  - type is "website" or "torznab" (Torznab / Jackett / Prowlarr)
 *  - address is the search address as saved, with {query} where the search word goes
 *  - on is "yes" or "no"
 *
 * Loading is forgiving, so a list typed in a spreadsheet also works: the header row is
 * optional, columns can come in any order when there is a header, a file with only
 * addresses (one per line) is fine, the type is worked out when it is missing, and a
 * website address with the word test in it is turned into a search address.
 */
object SourcesCsv {
    const val HEADER = "name,type,address,api_key,on"

    data class Entry(val type: String, val name: String, val url: String, val apikey: String, val enabled: Boolean)

    /** What a load found: the sources to add, how many were already there, and lines that could not be used. */
    data class Parsed(val entries: List<Entry>, val skipped: List<String>)

    fun write(rows: List<SourceRow>): String = buildString {
        append(HEADER).append("\r\n")
        rows.forEach { r ->
            append(listOf(r.name, if (r.type == "torznab") "torznab" else "website", r.url, r.apikey, if (r.enabled) "yes" else "no")
                .joinToString(",") { quote(it) }).append("\r\n")
        }
    }

    private fun quote(s: String): String =
        if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' || it == ';' } || s != s.trim()) "\"" + s.replace("\"", "\"\"") + "\"" else s

    /** Splits CSV text into rows of fields (RFC 4180 quoting; comma, semicolon or tab separated). */
    fun rows(text: String): List<List<String>> {
        val t = text.removePrefix(0xFEFF.toChar().toString())
        val firstLine = t.lineSequence().firstOrNull { it.isNotBlank() } ?: return emptyList()
        val sep = when {
            firstLine.count { it == ',' } > 0 -> ','
            firstLine.count { it == ';' } > 0 -> ';'
            firstLine.count { it == '\t' } > 0 -> '\t'
            else -> ','
        }
        val out = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val f = StringBuilder()
        var inQ = false
        var i = 0
        fun endField() { row.add(f.toString()); f.setLength(0) }
        fun endRow() { endField(); if (row.any { it.isNotBlank() }) out.add(row); row = ArrayList() }
        while (i < t.length) {
            val c = t[i]
            if (inQ) {
                if (c == '"') { if (i + 1 < t.length && t[i + 1] == '"') { f.append('"'); i++ } else inQ = false }
                else f.append(c)
            } else when (c) {
                '"' -> if (f.isBlank()) { f.setLength(0); inQ = true } else f.append(c)
                sep -> endField()
                '\r' -> { endRow(); if (i + 1 < t.length && t[i + 1] == '\n') i++ }
                '\n' -> endRow()
                else -> f.append(c)
            }
            i++
        }
        if (f.isNotEmpty() || row.isNotEmpty()) endRow()
        return out
    }

    fun parse(text: String): Parsed {
        val all = rows(text)
        if (all.isEmpty()) return Parsed(emptyList(), emptyList())
        val head = all.first().map { it.trim().lowercase() }
        val hasHeader = head.none { it.startsWith("http://") || it.startsWith("https://") } &&
            head.any { it in NAME || it in TYPE || it in URL || it in KEY || it in ON }
        val col = if (hasHeader) mapOf(
            "name" to head.indexOfFirst { it in NAME }, "type" to head.indexOfFirst { it in TYPE },
            "url" to head.indexOfFirst { it in URL }, "key" to head.indexOfFirst { it in KEY }, "on" to head.indexOfFirst { it in ON })
        else null
        val entries = ArrayList<Entry>()
        val skipped = ArrayList<String>()
        for ((n, r) in (if (hasHeader) all.drop(1) else all).withIndex()) {
            val line = n + (if (hasHeader) 2 else 1)
            fun at(k: String): String = col?.get(k)?.takeIf { it >= 0 }?.let { r.getOrNull(it) }?.trim() ?: ""
            // No header: the address is whichever field starts with http; the name is the field before it.
            val url: String; val name: String; val typeText: String; val key: String; val onText: String
            if (col != null) { url = at("url"); name = at("name"); typeText = at("type"); key = at("key"); onText = at("on") }
            else {
                val ui = r.indexOfFirst { it.trim().startsWith("http://", true) || it.trim().startsWith("https://", true) }
                url = if (ui >= 0) r[ui].trim() else ""
                name = if (ui > 0) r[ui - 1].trim() else ""
                typeText = r.firstOrNull { it.trim().lowercase() in TYPES }?.trim() ?: ""
                key = ""; onText = ""
            }
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
                skipped += "Line $line: no address starting with http:// or https://"; continue
            }
            val type = typeOf(typeText, url, key)
            val finalUrl = if (type == "site") SiteReader.toTemplate(url) else url
            if (finalUrl == null) { skipped += "Line $line: the address has no search word in it (search the site for test and use that results page)"; continue }
            val nice = name.ifBlank { hostOf(url) }
            val on = onText.lowercase() !in setOf("no", "n", "off", "false", "0", "disabled")
            entries += Entry(type, nice, finalUrl, key, on)
        }
        return Parsed(entries, skipped)
    }

    /** Preserve compatibility with old CSV syntax, but never install a plaintext or unsafe endpoint. */
    fun parseForImport(text: String): Parsed {
        val parsed = parse(text)
        val accepted = parsed.entries.filter { WebPolicy.secureUrl(it.url) }
        val rejected = parsed.entries.size - accepted.size
        return Parsed(accepted, if (rejected == 0) parsed.skipped else parsed.skipped + "$rejected source(s) require an HTTPS address without login details.")
    }

    /** Which entries are new, judged by address (ignoring case, a trailing slash and http/https). */
    fun newOnly(entries: List<Entry>, have: List<SourceRow>): Pair<List<Entry>, Int> {
        val seen = have.map { same(it.url) }.toMutableSet()
        val fresh = ArrayList<Entry>()
        var dup = 0
        for (e in entries) if (seen.add(same(e.url))) fresh += e else dup++
        return fresh to dup
    }

    fun summary(added: Int, already: Int, skipped: List<String>): String = buildString {
        append(when (added) { 0 -> "No new sources added"; 1 -> "Added 1 source"; else -> "Added $added sources" })
        if (already > 0) append(" · $already already here")
        if (skipped.isNotEmpty()) append(" · ${skipped.size} line${if (skipped.size == 1) "" else "s"} not used")
    }

    private fun same(u: String) = u.trim().lowercase().removePrefix("https://").removePrefix("http://").removePrefix("www.").trimEnd('/')
    private fun short(u: String) = if (u.length > 50) u.take(47) + "…" else u
    private fun hostOf(u: String) = Regex("^https?://([^/:?#]+)", RegexOption.IGNORE_CASE).find(u)?.groupValues?.get(1)?.removePrefix("www.") ?: "Source"

    private fun typeOf(t: String, url: String, key: String): String {
        val s = t.lowercase()
        return when {
            s.contains("torznab") || s.contains("jackett") || s.contains("prowlarr") -> "torznab"
            s.contains("web") || s.contains("site") -> "site"
            key.isNotBlank() || url.contains("/torznab", true) || url.contains("t=search", true) || url.contains("/api/v2.0/indexers", true) -> "torznab"
            else -> "site"
        }
    }

    private val NAME = setOf("name", "source", "title")
    private val TYPE = setOf("type", "kind")
    private val URL = setOf("address", "url", "link", "search address", "website")
    private val KEY = setOf("api_key", "apikey", "api key", "key")
    private val ON = setOf("on", "enabled", "active")
    private val TYPES = setOf("website", "site", "torznab", "jackett", "prowlarr")
}
