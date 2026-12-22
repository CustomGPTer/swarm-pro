// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.play

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import uk.jj.swarm.MediaPrivacy
import uk.jj.swarm.secure.PrivateDisk
import java.io.File
import java.io.IOException
import java.util.WeakHashMap

/** Tracks a playback request through seeks, decoder fallback and a lock/unlock cycle. */
internal class PlaybackAccess(private val paths: Set<String>) {
    private val epoch = MediaPrivacy.generation
    @Volatile private var cancelled = false
    init { synchronized(active) { active[this] = Unit } }
    fun checkOpen() {
        if (cancelled || MediaPrivacy.blocked || epoch != MediaPrivacy.generation) throw IOException("Playback closed")
    }
    fun checkAfter(bytes: ByteArray, offset: Int, read: Int) {
        try { checkOpen() } catch (e: IOException) {
            if (read > 0) bytes.fill(0, offset, offset + read)
            throw e
        }
    }
    companion object {
        private val active = WeakHashMap<PlaybackAccess, Unit>()
        fun revoke(paths: Set<String>) = synchronized(active) {
            active.keys.forEach { token -> if (token.paths.any { it in paths }) token.cancelled = true }
        }
    }
}

/** Seekable, local-only source for completed audio/video, subtitle sidecars and VLC callbacks. */
@UnstableApi
internal class PrivatePlayback(
    private val allowed: Map<Uri, File>,
    private val access: PlaybackAccess
) : BaseDataSource(false) {
    constructor(file: File, access: PlaybackAccess) : this(mapOf(Uri.parse("swarm://play") to file), access)
    private var file: PrivateDisk.Reader? = null
    private var current: Uri? = null
    private var remaining = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        access.checkOpen()
        val source = allowed[dataSpec.uri] ?: throw IOException("Unknown playback source")
        try {
            val reader = PrivateDisk.reader(source)
            try {
                val length = reader.length()
                if (dataSpec.position !in 0..length) throw IOException("Position past end of file")
                reader.seek(dataSpec.position)
                remaining = length - dataSpec.position
                if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining, dataSpec.length)
                access.checkOpen()
                current = dataSpec.uri
                file = reader
                transferStarted(dataSpec)
                return remaining
            } catch (e: Exception) {
                file = null
                current = null
                reader.close()
                throw e
            }
        } catch (e: Exception) { throw IOException("Unable to open private media", e) }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        access.checkOpen()
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val reader = file ?: throw IOException("Playback closed")
        val count = minOf(length.toLong(), remaining).toInt()
        val n = try { reader.read(buffer, offset, count) } catch (e: Exception) {
            buffer.fill(0, offset, offset + count)
            throw IOException("Unable to read private media", e)
        }
        access.checkAfter(buffer, offset, n)
        if (n <= 0) throw IOException("Incomplete private media")
        remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = current
    override fun close() {
        val reader = file ?: return
        file = null
        current = null
        remaining = 0L
        try { reader.close() } finally { transferEnded() }
    }
}
