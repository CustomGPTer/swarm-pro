// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.Priority
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentInfo
import uk.jj.swarm.engine.protectFileSelection
import java.io.File
import java.nio.file.Files

/** Uses real add parameters but never opens a network session. */
class FileSelection19Test {
    @Before fun loadEngine() = NativeLib.load()

    private fun magnet(suffix: String = "") = AddTorrentParams.parseMagnetUri(
        "magnet:?xt=urn:btih:0123456789012345678901234567890123456789$suffix"
    )

    @Test fun stalePrioritiesCannotReviveADeletedFile() {
        val params = magnet()
        params.filePriorities(arrayOf(Priority.LOW, Priority.TOP_PRIORITY, Priority.IGNORE))
        params.piecePriorities(arrayOf(Priority.TOP_PRIORITY))
        protectFileSelection(params, null, setOf(1, 4))
        assertEquals(listOf(Priority.LOW, Priority.IGNORE, Priority.IGNORE, Priority.DEFAULT, Priority.IGNORE),
            params.filePriorities().toList())
        assertTrue(params.piecePriorities().isEmpty())
    }

    @Test fun explicitMagnetSelectionStillSkipsUnlistedFiles() {
        val params = magnet("&so=0,2")
        protectFileSelection(params, null, setOf(2, 4))
        assertEquals(listOf(Priority.DEFAULT, Priority.IGNORE, Priority.IGNORE, Priority.IGNORE, Priority.IGNORE),
            params.filePriorities().toList())
        assertTrue(params.flags.and_(TorrentFlags.DEFAULT_DONT_DOWNLOAD).non_zero())
    }

    @Test fun pathSelectionBlocksPayloadUntilMetadataIsKnown() {
        val params = magnet("&so=0,2")
        protectFileSelection(params, setOf("folder/one"), setOf(0))
        assertTrue(params.flags.and_(TorrentFlags.DEFAULT_DONT_DOWNLOAD).non_zero())
        assertTrue(params.filePriorities().isEmpty())
    }

    @Test fun metadataRespectsRemovalEvenIfAnOlderSelectionIncludesTheFile() {
        val folder = Files.createTempDirectory("swarm-selection").toFile()
        try {
            for (name in listOf("one", "two", "three")) File(folder, name).writeText(name)
            val bytes = TorrentBuilder().path(folder).creator("test").generate().entry().bencode()
            val params = AddTorrentParams().apply { torrentInfo = TorrentInfo.bdecode(bytes) }
            val fs = params.torrentInfo.files()
            val actual = (0 until fs.numFiles()).filterNot { fs.padFileAt(it) }
            assertEquals(3, actual.size)
            val (deleted, keep, skip) = actual
            protectFileSelection(params, setOf(fs.filePath(deleted), fs.filePath(keep)), setOf(deleted))
            val priorities = params.filePriorities()
            assertEquals(Priority.IGNORE, priorities[deleted])
            assertEquals(Priority.DEFAULT, priorities[keep])
            assertEquals(Priority.IGNORE, priorities[skip])
            protectFileSelection(params, setOf(fs.filePath(deleted)), setOf(deleted))
            assertTrue(params.filePriorities().all { it == Priority.IGNORE })
        } finally { folder.deleteRecursively() }
    }

    @Test fun unrelatedPrioritiesAreUnchanged() {
        val params = magnet()
        params.filePriorities(arrayOf(Priority.LOW))
        params.piecePriorities(arrayOf(Priority.TOP_PRIORITY))
        protectFileSelection(params, null, emptySet())
        assertEquals(listOf(Priority.LOW), params.filePriorities().toList())
        assertEquals(listOf(Priority.TOP_PRIORITY), params.piecePriorities().toList())
    }
}
