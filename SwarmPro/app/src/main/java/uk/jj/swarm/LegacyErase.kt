// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

/** Logical overwrite and read-back for pre-encryption downloads. Flash wear
 * levelling can preserve physical copies outside an app's address space. */
internal object LegacyErase {
    private const val BLOCK = 256 * 1024
    fun overwrite(file: File): Boolean = try {
        FileChannel.open(file.toPath(), READ, WRITE, NOFOLLOW_LINKS).use { ch ->
            val size = ch.size()
            val bytes = ByteArray(BLOCK)
            val zero = ByteArray(BLOCK)
            val buf = ByteBuffer.wrap(bytes)
            try {
                // Skip all-zero blocks. A sparse partial download should never
                // consume its entire declared length just to be removed.
                var pos = 0L
                while (pos < size) {
                    val n = minOf(BLOCK.toLong(), size - pos).toInt()
                    buf.clear(); buf.limit(n)
                    while (buf.hasRemaining()) check(ch.read(buf, pos + buf.position()) > 0)
                    if ((0 until n).any { bytes[it] != 0.toByte() }) {
                        val out = ByteBuffer.wrap(zero, 0, n)
                        while (out.hasRemaining()) check(ch.write(out, pos + out.position()) > 0)
                    }
                    pos += n
                }
                ch.force(true)
                check(ch.size() == size)
                ch.position(0)
                while (ch.position() < size) {
                    buf.clear()
                    val n = ch.read(buf)
                    check(n > 0 && (0 until n).all { bytes[it] == 0.toByte() })
                }
                ch.size() == size && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)
            } finally { bytes.fill(0) }
        }
    } catch (_: Exception) { false }
}
