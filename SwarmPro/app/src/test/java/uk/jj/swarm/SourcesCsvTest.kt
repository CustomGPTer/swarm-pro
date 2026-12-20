// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.jj.swarm.search.SourcesCsv

/** Sources CSV backup: save, load on a new install, and hand-made files. */
class SourcesCsvTest {
    private val rows = listOf(
        SourceRow(1, "site", "Example, the site", "https://example.org/search?q={query}&cat=all", "", true),
        SourceRow(2, "torznab", "Home \"Jackett\"", "http://192.168.1.5:9117/api/v2.0/indexers/all/results/torznab/", "abc123", false),
        SourceRow(3, "site", "Plain", "https://plain.example/s/{query}/1/", "", true),
    )

    @Test fun roundTrip() {
        val csv = SourcesCsv.write(rows)
        assertTrue(csv.startsWith(SourcesCsv.HEADER + "\r\n"))
        val p = SourcesCsv.parse(csv)
        assertEquals(emptyList<String>(), p.skipped)
        assertEquals(3, p.entries.size)
        rows.zip(p.entries).forEach { (r, e) ->
            assertEquals(r.name, e.name); assertEquals(r.type, e.type); assertEquals(r.url, e.url); assertEquals(r.apikey, e.apikey); assertEquals(r.enabled, e.enabled)
        }
    }

    @Test fun duplicatesNotAddedTwice() {
        val p = SourcesCsv.parse(SourcesCsv.write(rows))
        val have = listOf(SourceRow(9, "site", "Already", "http://www.example.org/search?q={query}&cat=all/", "", true))
        val (fresh, dup) = SourcesCsv.newOnly(p.entries + p.entries, have)
        assertEquals(2, fresh.size)
        assertEquals(4, dup)
        assertEquals("Added 2 sources · 4 already here", SourcesCsv.summary(fresh.size, dup, emptyList()))
    }

    @Test fun handMadeSpreadsheet() {
        // Excel style: BOM, semicolons, columns in another order, header words that differ.
        val csv = "\uFEFFURL;Name;Enabled;Type\r\nhttps://one.example/search?q=test;One;no;website\r\nhttps://two.example/?s=TEST;;;\r\nnot an address;Bad;;\r\n"
        val p = SourcesCsv.parse(csv)
        assertEquals(2, p.entries.size)
        assertEquals("https://one.example/search?q={query}", p.entries[0].url)
        assertFalse(p.entries[0].enabled)
        assertEquals("https://two.example/?s={query}", p.entries[1].url)
        assertEquals("two.example", p.entries[1].name)
        assertEquals(1, p.skipped.size)
        assertTrue(p.skipped[0].startsWith("Line 4"))
    }

    @Test fun justAddresses() {
        val p = SourcesCsv.parse("https://a.example/search/test\nhttps://b.example/home\nhttp://jackett:9117/api/v2.0/indexers/x/results/torznab/\n\n")
        assertEquals(listOf("https://a.example/search/{query}", "http://jackett:9117/api/v2.0/indexers/x/results/torznab/"), p.entries.map { it.url })
        assertEquals("torznab", p.entries[1].type)
        assertEquals(1, p.skipped.size)   // b.example has no search word in it
    }

    @Test fun quotedLineBreaksAndEmpty() {
        assertEquals(listOf(listOf("a\nb", "c\"d")), SourcesCsv.rows("\"a\nb\",\"c\"\"d\""))
        assertTrue(SourcesCsv.parse("").entries.isEmpty())
        assertEquals("No new sources added", SourcesCsv.summary(0, 0, emptyList()))
    }
}
