// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.ByteArrayDataSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.play.Formats
import uk.jj.swarm.play.SeqReader
import java.io.IOException

/** Swarm Pro 1.3: the all-formats engine's file reader, and which engine opens which file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AllFormatsTest {
    private val data = ByteArray(300_000) { (it * 31 + 7).toByte() }

    @Test fun readsAnywhereAndOnlyReopensOnJumps() {
        val r = SeqReader(data.size.toLong()) { ByteArrayDataSource(data) }
        val buf = ByteArray(4096)
        // reading straight through keeps one source open
        var at = 0L
        while (at < 100_000) { val n = r.read(at, buf, buf.size); assertArrayEquals(data.copyOfRange(at.toInt(), at.toInt() + n), buf.copyOf(n)); at += n }
        assertEquals(1, r.opens)
        // a jump (seeking, or reading the index at the end) reopens at the new place
        val n = r.read(250_000, buf, buf.size)
        assertEquals(4096, n)
        assertArrayEquals(data.copyOfRange(250_000, 254_096), buf)
        assertEquals(2, r.opens)
        // the last bytes: a short read, then nothing
        assertEquals(1000, r.read(data.size - 1000L, buf, buf.size))
        assertArrayEquals(data.copyOfRange(data.size - 1000, data.size), buf.copyOf(1000))
        assertEquals(0, r.read(data.size.toLong(), buf, buf.size))
        r.close()
    }

    @Test fun stopsReadingOnceClosed() {
        val r = SeqReader(data.size.toLong()) { ByteArrayDataSource(data) }
        r.abort()
        try { r.read(0, ByteArray(10), 10); throw AssertionError("should not read after abort") } catch (e: IOException) { }
    }

    @Test fun choosesTheRightEngine() {
        for (n in listOf("film.wmv", "Old.RMVB", "dvd.vob", "clip.mpg", "camcorder.m2ts", "show.mts", "a.divx", "x.ogm", "raw.hevc", "rec.asf"))
            assertTrue(n, Formats.allFormatsFirst(n))
        for (n in listOf("film.mkv", "film.mp4", "a.webm", "b.mov", "c.ts", "d.avi", "e.flv", "f.3gp"))
            assertFalse(n, Formats.allFormatsFirst(n))
        assertTrue(Formats.isFormatError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED))
        assertTrue(Formats.isFormatError(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
        assertTrue(Formats.isFormatError(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        assertTrue(Formats.isFormatError(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED))
        assertFalse(Formats.isFormatError(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertFalse(Formats.isFormatError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        // every type that goes to the all-formats engine is listed as a video
        for (e in Formats.ALL_FORMATS_FIRST) assertTrue(e, Kind.isVideo("a.$e"))
    }

    @Test fun refusesFilesOfLinks() {
        fun b(t: String) = t.toByteArray(Charsets.UTF_8)
        // streaming playlists, playlists and stream descriptions, however they are dressed up
        for (t in listOf("#EXTM3U\n#EXT-X-VERSION:3\nhttp://x.example/a.ts", "\uFEFF  #EXTM3U\nhttps://x/1.ts", "<?xml version=\"1.0\"?><MPD></MPD>",
                "<MPD xmlns=\"urn:mpeg:dash\">", "<SmoothStreamingMedia>", "[playlist]\nFile1=http://x/a", "[Reference]\r\nRef1=http://x/a.asf",
                "<ASX version=\"3.0\"><entry><ref href=\"mms://x\"/></entry></ASX>", "http://x.example/film.mkv", "rtsp://10.0.0.1/stream",
                "v=0\no=- 0 0 IN IP4 1.2.3.4", "just some words and a link https://x.example/v and more words"))
            assertTrue(t, Formats.isLinkList(b(t)))
        assertTrue("UTF-16 text", Formats.isLinkList(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), '#'.code.toByte(), 0)))
        // real video files start with binary data
        val mkv = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x9F.toByte(), 0x42, 0x86.toByte(), 0x81.toByte(), 0x01)
        val mp4 = byteArrayOf(0, 0, 0, 0x20) + b("ftypisom") + ByteArray(20)
        val ts = ByteArray(376) { if (it % 188 == 0) 0x47 else if (it % 188 == 1) 0x40 else 0 }
        val ps = byteArrayOf(0, 0, 1, 0xBA.toByte(), 0x44, 0, 4, 0, 4, 1)
        val asf = byteArrayOf(0x30, 0x26, 0xB2.toByte(), 0x75, 0x8E.toByte(), 0x66, 0xCF.toByte(), 0x11)
        val rm = b(".RMF") + byteArrayOf(0, 0, 0, 0x12)
        val y4m = b("YUV4MPEG2 W320 H240 F25:1 Ip A1:1 C420jpeg\nFRAME\n") + ByteArray(400) { (0x80 + it % 60).toByte() }
        for ((name, v) in listOf("mkv" to mkv, "mp4" to mp4, "ts" to ts, "vob" to ps, "wmv" to asf, "rmvb" to rm, "y4m" to y4m))
            assertFalse(name, Formats.isLinkList(v))
        assertFalse("empty", Formats.isLinkList(ByteArray(0)))
    }
}
