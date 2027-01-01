// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import uk.jj.swarm.play.Formats
import uk.jj.swarm.play.Formats.Plan
import uk.jj.swarm.play.NoPicture

/** 1.9.8: a video never plays as sound over a black screen when Swarm Pro has a way to show it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class Picture198Test {
    private fun format(mime: String, codecs: String? = null, color: ColorInfo? = null) = Format.Builder().setSampleMimeType(mime).setCodecs(codecs).setColorInfo(color).setWidth(1280).setHeight(720).build()
    private val sound = format(MimeTypes.AUDIO_AAC, "mp4a.40.2")
    private fun tracks(vararg t: Pair<Format, Int>) = Tracks(t.map { (f, support) -> Tracks.Group(TrackGroup(f), false, intArrayOf(support), booleanArrayOf(true)) })

    private fun decoder(mime: String, vararg profiles: Int) {
        val f = MediaFormat.createVideoFormat(mime, 1920, 1080)
        val levels = profiles.map { p -> CodecProfileLevel().apply { profile = p; level = if (mime == MimeTypes.VIDEO_H265) CodecProfileLevel.HEVCHighTierLevel62 else CodecProfileLevel.AVCLevel52 } }.toTypedArray()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName("c2.test.${mime.substringAfter('/')}.decoder").setCapabilities(
            MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder().setMediaFormat(f).setProfileLevels(levels).setColorFormats(intArrayOf(0x7F420888)).build()).build())
    }

    @Before @After fun clear() { ShadowMediaCodecList.reset(); MediaCodecUtil.clearDecoderInfoCache() }

    @Test fun aPictureTheMainPlayerLeftOutGoesToTheOtherPlayer() {
        val only = tracks(sound to C.FORMAT_HANDLED)
        assertEquals(Plan.HAND_OVER, Formats.plan(only, "old divx.avi") { true })
        assertEquals("a shared video with no name", Plan.HAND_OVER, Formats.plan(only, "") { true })
        assertEquals("music stays", Plan.PLAY, Formats.plan(only, "song.m4a") { true })
        assertEquals("nothing listed yet", Plan.PLAY, Formats.plan(Tracks.EMPTY, "a.avi") { true })
    }

    @Test fun whatTheMainPlayerCanShowStaysThere() {
        val h264 = format(MimeTypes.VIDEO_H264, "avc1.640028")
        assertEquals(Plan.PLAY, Formats.plan(tracks(h264 to C.FORMAT_HANDLED, sound to C.FORMAT_HANDLED), "a.mkv", Formats::phoneDecodes))
        assertEquals("a silent video", Plan.PLAY, Formats.plan(tracks(h264 to C.FORMAT_HANDLED), "a.mkv", Formats::phoneDecodes))
        assertEquals("bigger than the phone promises", Plan.PLAY, Formats.plan(tracks(h264 to C.FORMAT_EXCEEDS_CAPABILITIES, sound to C.FORMAT_HANDLED), "a.mkv", Formats::phoneDecodes))
        // as before 1.9.8
        assertEquals(Plan.HAND_OVER, Formats.plan(tracks(h264 to C.FORMAT_UNSUPPORTED_SUBTYPE, sound to C.FORMAT_HANDLED), "a.mkv", Formats::phoneDecodes))
        assertEquals(Plan.HAND_OVER, Formats.plan(tracks(h264 to C.FORMAT_HANDLED, sound to C.FORMAT_UNSUPPORTED_SUBTYPE), "a.mkv", Formats::phoneDecodes))
        assertEquals(Plan.HAND_OVER, Formats.plan(tracks(sound to C.FORMAT_UNSUPPORTED_SUBTYPE), "song.m4a", Formats::phoneDecodes))
    }

    @Test fun aColourDepthThePhoneIsNotMadeForUsesTheBuiltInDecoder() {
        val ten = format(MimeTypes.VIDEO_H264, "avc1.6E0028")
        decoder(MimeTypes.VIDEO_H264, CodecProfileLevel.AVCProfileBaseline, CodecProfileLevel.AVCProfileMain, CodecProfileLevel.AVCProfileHigh)
        for (support in listOf(C.FORMAT_EXCEEDS_CAPABILITIES, C.FORMAT_HANDLED))
            assertEquals(Plan.HAND_OVER_BUILT_IN, Formats.plan(tracks(ten to support, sound to C.FORMAT_HANDLED), "a.mkv", Formats::phoneDecodes))
        clear()
        decoder(MimeTypes.VIDEO_H264, CodecProfileLevel.AVCProfileHigh, CodecProfileLevel.AVCProfileHigh10)
        assertEquals("a phone that is made for it", Plan.PLAY, Formats.plan(tracks(ten to C.FORMAT_HANDLED, sound to C.FORMAT_HANDLED), "a.mkv", Formats::phoneDecodes))
    }

    @Test fun hdrStaysOnADecoderForTenBitColour() {
        val hdr = ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT2020).setColorRange(C.COLOR_RANGE_LIMITED).setColorTransfer(C.COLOR_TRANSFER_ST2084).build()
        decoder(MimeTypes.VIDEO_H265, CodecProfileLevel.HEVCProfileMain, CodecProfileLevel.HEVCProfileMain10)
        assertTrue(Formats.phoneDecodes(format(MimeTypes.VIDEO_H265, "hvc1.2.4.L150.B0", hdr)))
        assertTrue(Formats.phoneDecodes(format(MimeTypes.VIDEO_H265, "hvc1.2.4.L150.B0")))
        assertFalse("4:2:2 and 12-bit, which Android has no name for", Formats.phoneDecodes(format(MimeTypes.VIDEO_H265, "hvc1.4.10.L93.9D.8")))
        clear(); decoder(MimeTypes.VIDEO_H265, CodecProfileLevel.HEVCProfileMain)
        assertFalse(Formats.phoneDecodes(format(MimeTypes.VIDEO_H265, "hvc1.2.4.L150.B0", hdr)))
        assertTrue(Formats.phoneDecodes(format(MimeTypes.VIDEO_H265, "hvc1.1.6.L93.B0")))
    }

    @Test fun onlyUnusualColourIsChecked() {
        for (c in listOf("avc1.42C01E", "avc1.4D401F", "avc1.640028", "hvc1.1.6.L93.B0", "hev1.A1.6.L93", "vp09.00.41.08", "av01.0.08M.08", "mp4v.20.9", "vp8", "", "avc1", "avc1.zz", null))
            assertFalse("$c", Formats.isDemanding(c))
        for (c in listOf("avc1.6E0028", "avc1.7A001E", "avc1.F4000D", "avc1.2C0028", "hvc1.2.4.L150.B0", "hev1.4.10.L93.9D.8", "vp09.02.10.10", "av01.0.08M.10", "av01.1.08M.08"))
            assertTrue(c, Formats.isDemanding(c))
    }

    @Test fun aDecoderThatGaveUpIsNotTriedAgain() {
        fun error(code: Int) = PlaybackException("x", null, code)
        assertTrue(Formats.isDecoderError(error(PlaybackException.ERROR_CODE_DECODING_FAILED)))
        assertTrue(Formats.isDecoderError(error(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)))
        assertFalse(Formats.isDecoderError(error(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)))
        assertFalse(Formats.isDecoderError(error(PlaybackException.ERROR_CODE_IO_UNSPECIFIED)))
    }

    @Test fun noPictureIsNoticedButWaitingIsNot() {
        fun ticks(n: Int, playing: Boolean, stalled: Boolean, w: NoPicture = NoPicture()) = (1..n).any { w.tooLong(playing, stalled) }
        assertFalse(ticks(7, playing = true, stalled = false)); assertTrue(ticks(8, playing = true, stalled = false))
        assertFalse(ticks(19, playing = false, stalled = true)); assertTrue(ticks(20, playing = false, stalled = true))
        assertFalse("a download that is slow to arrive", ticks(1000, playing = false, stalled = false))
        // stops and starts while a download arrives
        val w = NoPicture(); repeat(50) { assertFalse(ticks(15, playing = false, stalled = true, w)); assertFalse(w.tooLong(playing = false, stalled = false)) }
    }
}
