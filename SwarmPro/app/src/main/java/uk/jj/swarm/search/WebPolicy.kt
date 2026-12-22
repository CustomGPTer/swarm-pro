// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.search

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The same policy is used on input, restore, background execution and redirects. */
object WebPolicy {
    private fun parse(raw: String): HttpUrl? {
        val s = raw.trim()
        if (s.any { it.code < 32 || it == '\\' } || !s.startsWith("https://", true)) return null
        val authority = s.substring(8).takeWhile { it != '/' && it != '?' && it != '#' }
        if (authority.isBlank() || '@' in authority || '{' in authority || '}' in authority) return null
        return s.toHttpUrlOrNull()?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
    }

    fun secureUrl(raw: String) = parse(raw) != null

    /** Browser links may be upgraded in place. Never replay credentials over plaintext. */
    fun browserUrl(input: String): String? {
        val s = input.trim()
        return parse(if (s.startsWith("http://", true)) "https://" + s.substring(7) else s)?.toString()
    }

    /** User-facing labels must not echo URL tokens, private paths or query strings. */
    fun siteLabel(url: String): String = parse(url)?.host ?: "Requires HTTPS"

    /** Only offer plain CSV for simple, public search templates. Private endpoints use encrypted backup. */
    fun exportable(type: String, address: String, key: String): Boolean {
        if (type != "site" || key.isNotBlank()) return false
        val url = parse(address) ?: return false
        if (url.fragment != null || url.querySize > 1) return false
        if (url.querySize == 1 && (url.queryParameterName(0).lowercase() !in setOf("q", "query", "search", "s", "term", "keyword")
            || url.queryParameterValue(0) != "{query}")) return false
        return url.pathSegments.all { it.isEmpty() || it == "{query}" || it.lowercase() in setOf("search", "torrents", "find", "index.php", "search.php", "results") }
    }

    fun browserTransfer(raw: String): String? {
        val text = raw.trim()
        if (text.length > 16384 || text.any { it.code < 32 }) return null
        if (text.startsWith("magnet:?", true)) return text
        // Never let an embedded query change a web transfer into a different magnet.
        if (text.contains("magnet:", true)) return null
        return browserUrl(text)
    }
}
