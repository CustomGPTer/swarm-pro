// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.play

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Track
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser

/**
 * 1.9.6: the main player's file parsers, with one gap closed.
 *
 * MP4 files saved from a web stream are made of many short sections, and each section says which entry in the track's
 * list of descriptions it uses. Some tools remove an entry and leave the sections pointing at the old number. Media3
 * looks that number up without checking it, so the file stopped with "ArrayIndexOutOfBoundsException: length=1;
 * index=1" (Track.getSampleDescriptionEncryptionBox, the same in every version up to 1.11.2). The lookup is only for
 * copy protection, so for a track that has none it is taken away and the file plays.
 */
@UnstableApi
internal class Parsers : ExtractorsFactory {
    private val standard = DefaultExtractorsFactory()
    private var subtitles: SubtitleParser.Factory = DefaultSubtitleParserFactory()
    private var readSubtitles = true
    private var dependencyCodecs = 0

    @Synchronized override fun setSubtitleParserFactory(factory: SubtitleParser.Factory): ExtractorsFactory = apply {
        subtitles = factory; standard.setSubtitleParserFactory(factory)
    }

    @Deprecated("Follows Media3")
    @Suppress("DEPRECATION")
    @Synchronized override fun experimentalSetTextTrackTranscodingEnabled(enabled: Boolean): ExtractorsFactory = apply {
        readSubtitles = enabled; standard.experimentalSetTextTrackTranscodingEnabled(enabled)
    }

    @Synchronized override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: @C.VideoCodecFlags Int): ExtractorsFactory = apply {
        dependencyCodecs = codecs; standard.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs)
    }

    override fun createExtractors(): Array<Extractor> = createExtractors(Uri.EMPTY, emptyMap())

    @Synchronized override fun createExtractors(uri: Uri, headers: Map<String, List<String>>): Array<Extractor> {
        val list = standard.createExtractors(uri, headers)
        for (i in list.indices) if (list[i].javaClass == FragmentedMp4Extractor::class.java) list[i] = Sections(
            subtitles,
            FragmentedMp4Extractor.codecsToParseWithinGopSampleDependenciesAsFlags(dependencyCodecs) or
                if (readSubtitles) 0 else FragmentedMp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA
        )
        return list
    }

    private class Sections(subtitles: SubtitleParser.Factory, flags: Int) : FragmentedMp4Extractor(subtitles, flags) {
        override fun modifyTrack(track: Track?): Track? = track?.let { withoutUnusedLookup(it) }
    }

    companion object {
        /** More descriptions than any real file lists. */
        private const val MOST = 64

        /** The same track with no copy-protection list, or [t] itself if any of its descriptions is copy-protected. */
        internal fun withoutUnusedLookup(t: Track): Track {
            // The list has no length to ask for, so go through it until it ends.
            for (i in 0 until MOST) {
                val entry = try { t.getSampleDescriptionEncryptionBox(i) } catch (_: IndexOutOfBoundsException) { break }
                if (entry != null) return t
            }
            return Track(t.id, t.type, t.timescale, t.movieTimescale, t.durationUs, t.mediaDurationUs, t.format,
                t.sampleTransformation, null, t.nalUnitLengthFieldLength, t.editListDurations, t.editListMediaTimes)
        }
    }
}
