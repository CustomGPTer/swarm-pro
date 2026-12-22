// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import org.junit.Assert.*
import org.junit.Test
import uk.jj.swarm.search.WebPolicy

/** Pure tests. No DNS, sockets, app data, logins or external services. */
class WebPolicy18Test {
    @Test fun httpsSourcesAndFeeds() {
        listOf("https://example.org/", "HTTPS://example.org/a?q={query}", "https://[::1]:8443/api", "https://192.168.0.2:8443/search").forEach {
            assertTrue(it, WebPolicy.secureUrl(it))
        }
    }

    @Test fun httpLocalAndRemoteAreBothBlocked() {
        listOf("http://192.168.0.2:9117/api", "HTTP://example.org/rss", "http://localhost/", "http://[::1]/api").forEach {
            assertFalse(it, WebPolicy.secureUrl(it))
        }
    }

    @Test fun malformedAndCredentialBearingUrls() {
        listOf("file:///data/file", "javascript:void(0)", "content://app/files", "https://", "https:///empty", "https://x:70000/",
            "https://x:y@example.org/a", "https://x@example.org", "https://example.org\\x", "https://example.org/\nfoo",
            "https://{query}.example.org/").forEach { assertFalse(it, WebPolicy.secureUrl(it)) }
    }

    @Test fun addressAndTransferUpgrade() {
        assertEquals("https://example.org/path", WebPolicy.browserUrl("http://example.org/path"))
        assertEquals("https://example.org/a.torrent", WebPolicy.browserTransfer("http://example.org/a.torrent"))
        assertNull(WebPolicy.browserTransfer("https://example.org/a?u=magnet:?x"))
        assertNull(WebPolicy.browserTransfer("file:///download.torrent"))
        assertNull(WebPolicy.browserTransfer("https://a/" + "x".repeat(20000)))
        assertEquals("magnet:?xt=urn:btih:123", WebPolicy.browserTransfer("magnet:?xt=urn:btih:123"))
    }

    @Test fun labelsHideTokens() {
        assertEquals("example.org", WebPolicy.siteLabel("https://example.org/private/test?apikey=example"))
        assertEquals("Requires HTTPS", WebPolicy.siteLabel("http://example.org/private?api_key=example"))
    }

    @Test fun csvPrivateRowsExcluded() {
        assertTrue(WebPolicy.exportable("site", "https://example.org/search?q={query}", ""))
        assertTrue(WebPolicy.exportable("site", "https://example.org/search/{query}", ""))
        assertFalse(WebPolicy.exportable("site", "https://example.org/search?q={query}", "dummy"))
        assertFalse(WebPolicy.exportable("torznab", "https://example.org/", ""))
        assertFalse(WebPolicy.exportable("site", "https://example.org/search?q={query}&apikey=example", ""))
        assertFalse(WebPolicy.exportable("site", "https://example.org/secret/search/{query}", ""))
        assertFalse(WebPolicy.exportable("site", "https://example.org/search?q={query}#secret", ""))
        assertFalse(WebPolicy.exportable("site", "http://example.org/search?q={query}", ""))
    }
}
