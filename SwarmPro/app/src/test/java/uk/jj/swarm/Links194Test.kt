// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import org.junit.Assert.*
import org.junit.Test
import uk.jj.swarm.engine.HomeNetwork

/** 1.9.4: what goes into a shared link, and which web links are refused. */
class Links194Test {
    private val head = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Some+film"

    @Test fun aPrivateTorrentsLinkHasNoTrackersOrWebLinks() {
        val s = Magnet.shareable("$head&tr=https%3A%2F%2Ftracker.example%2Fannounce&ws=https%3A%2F%2Ffiles.example%2Ff&x.pe=10.0.0.5%3A6881", true)
        assertEquals(head, s.link)
        assertTrue(s.trimmed)
    }

    @Test fun ordinaryTrackersStayAndKeysGo() {
        val open = "&tr=udp%3A%2F%2Ftracker.opentrackr.org%3A1337%2Fannounce&tr=http%3A%2F%2Fbt1.archive.org%3A6969%2Fannounce&tr=https%3A%2F%2Ftracker.example%2Fannounce.php"
        assertEquals(Magnet.Shared(head + open, false), Magnet.shareable(head + open, false))
        for (bad in listOf("https%3A%2F%2Ftracker.example%2F0123456789abcdef0123456789abcdef%2Fannounce", "https%3A%2F%2Ftracker.example%2Fannounce.php%3Fpasskey%3Dabc",
            "https%3A%2F%2Fuser%3Apass%40tracker.example%2Fannounce", "http%3A%2F%2Ftracker.example%2Fannounce%2FAbCdEfGh12345678")) {
            val s = Magnet.shareable("$head$open&tr=$bad", false)
            assertEquals(bad, head + open, s.link)
            assertTrue(s.trimmed)
        }
        assertEquals("$head&ws=https%3A%2F%2Ffiles.example%2Ff", Magnet.shareable("$head&ws=https%3A%2F%2Ffiles.example%2Ff&ws=https%3A%2F%2Ffiles.example%2Ff%3Ftoken%3D1", false).link)
    }

    @Test fun numberedPartsAreTreatedTheSame() {
        assertEquals("magnet:?xt.1=urn:btih:0123456789abcdef0123456789abcdef01234567", Magnet.shareable("magnet:?xt.1=urn:btih:0123456789abcdef0123456789abcdef01234567&tr.1=udp%3A%2F%2Fa.example%2Fannounce", true).link)
    }

    @Test fun publicWebLinksAreAllowed() {
        for (u in listOf("https://archive.org/download/", "http://files.example.com/film.mp4", "http://93.184.216.34/f", "http://[2606:4700::1111]/f", "https://my.homestead.org/f"))
            assertTrue(u, HomeNetwork.outside(u))
    }

    @Test fun homeWebLinksAreRefusedHoweverTheyAreWritten() {
        for (u in listOf("http://192.168.1.1/", "http://10.0.0.1/admin", "http://172.16.0.1/", "http://172.31.255.1/", "http://127.0.0.1:8080/", "http://169.254.1.1/", "http://100.64.0.1/",
            "http://0.0.0.0/", "http://localhost/", "http://router/", "http://router.local/", "http://nas.lan/x", "http://hub.home/", "http://box.home.arpa/", "http://3232235777/", "http://0xC0A80101/",
            "http://192.168.257/", "http://0300.0250.1.1/", "http://192.168.001.001/", "http://[::1]/", "http://[fe80::1]/", "http://[fd00::1]/", "http://[::ffff:192.168.1.1]/", "http://224.0.0.1/",
            "http://192.168.1.1./", "ftp://files.example.com/f", "file:///etc/hosts", "not a link", ""))
            assertFalse(u, HomeNetwork.outside(u))
    }
}
