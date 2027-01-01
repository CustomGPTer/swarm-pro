// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.play.PlaybackAccess
import uk.jj.swarm.play.PrivatePlayback
import uk.jj.swarm.play.SeqReader
import uk.jj.swarm.secure.Argon2
import uk.jj.swarm.secure.Keyring
import uk.jj.swarm.secure.PrivateDisk
import uk.jj.swarm.secure.Vault
import java.io.File

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrivatePlayback19Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext<Application>()
    private val bytes = ByteArray(128 * 1024 + 3) { (it * 17 + 1).toByte() }
    private fun encrypted(name: String) = File(Store.privateRoot(ctx), name).also { PrivateDisk.encrypt(bytes.inputStream(), it) }
    @Before fun setup() {
        Prefs.init(ctx)
        AppLock.init(ctx)
        PrivateDisk.init(ctx)
        Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
        AppLock.turnOn("8146")
    }

    @Test fun musicAndSubtitleSourcesSeekRejectUnlistedUrisAndRevoke() {
        val track = encrypted("album.flac")
        val sub = encrypted("captions.srt")
        val files = listOf(track, sub).associateBy { Uri.fromFile(it) }
        val grant = PlaybackAccess(files.values.map { it.absolutePath }.toSet())
        val source = PrivatePlayback(files, grant)
        assertTrue(runCatching { source.open(DataSpec(Uri.parse("https://example.invalid/"))) }.isFailure)
        for (uri in files.keys) {
            val spec = DataSpec.Builder().setUri(uri).setPosition(16380).setLength(20).build()
            assertEquals(20L, source.open(spec))
            val output = ByteArray(20)
            assertEquals(20, source.read(output, 0, output.size))
            assertArrayEquals(bytes.copyOfRange(16380, 16400), output)
            assertEquals(C.RESULT_END_OF_INPUT, source.read(output, 0, output.size))
            source.close()
        }
        source.open(DataSpec(Uri.fromFile(track)))
        PlaybackAccess.revoke(setOf("unrelated"))
        assertEquals(1, source.read(ByteArray(1), 0, 1))
        PlaybackAccess.revoke(setOf(track.absolutePath))
        assertTrue(runCatching { source.read(ByteArray(1), 0, 1) }.isFailure)
        source.close()
    }

    private fun held(source: PrivatePlayback): ByteArray {
        val ahead = source.javaClass.getDeclaredField("ahead").apply { isAccessible = true }.get(source)
        return ahead.javaClass.getDeclaredField("held").apply { isAccessible = true }.get(ahead) as ByteArray
    }

    /** 1.9.8: an MKV is read a few bytes at a time. Each of those reads used to decrypt a whole page again. */
    @Test fun smallReadsComeFromMemoryAndNothingIsLeftInIt() {
        val file = encrypted("film.mkv"); val grant = PlaybackAccess(setOf(file.absolutePath))
        val source = PrivatePlayback(file, grant); val rnd = java.util.Random(7)
        for (start in listOf(0, 1, 16383, 65535, 65536, bytes.size - 5)) {
            source.open(DataSpec.Builder().setUri(Uri.parse("swarm://play")).setPosition(start.toLong()).build())
            val all = java.io.ByteArrayOutputStream(); val b = ByteArray(70_000)
            while (true) {
                // mostly tiny, sometimes bigger than what is held
                val want = if (rnd.nextInt(20) == 0) 1 + rnd.nextInt(b.size) else 1 + rnd.nextInt(9)
                val n = source.read(b, 0, want); if (n == C.RESULT_END_OF_INPUT) break
                assertTrue(n in 1..want); all.write(b, 0, n)
            }
            assertArrayEquals("from $start", bytes.copyOfRange(start, bytes.size), all.toByteArray())
            source.close()
            assertTrue("wiped when closed", held(source).all { it == 0.toByte() })
        }
        // A length that stops short of the file's end is kept to.
        assertEquals(10L, source.open(DataSpec.Builder().setUri(Uri.parse("swarm://play")).setPosition(100).setLength(10).build()))
        val b = ByteArray(64); var got = 0; while (true) { val n = source.read(b, got, 3); if (n < 0) break; got += n }
        assertEquals(10, got); assertArrayEquals(bytes.copyOfRange(100, 110), b.copyOf(10)); source.close()

        // Losing access wipes it at the next read, before anything more is handed over.
        source.open(DataSpec(Uri.parse("swarm://play")))
        assertEquals(1, source.read(b, 0, 1)); assertTrue("something is held", held(source).any { it != 0.toByte() })
        PlaybackAccess.revoke(setOf(file.absolutePath)); b.fill(0)
        assertTrue(runCatching { source.read(b, 0, 1) }.isFailure)
        assertEquals(0, b[0].toInt()); assertTrue("wiped", held(source).all { it == 0.toByte() }); source.close()

        // Locking does the same, and unlocking doesn't bring it back.
        val again = PrivatePlayback(file, PlaybackAccess(setOf(file.absolutePath)))
        again.open(DataSpec(Uri.parse("swarm://play"))); assertEquals(1, again.read(b, 0, 1))
        AppLock.lock()
        assertTrue(runCatching { again.read(b, 0, 1) }.isFailure); assertTrue(held(again).all { it == 0.toByte() })
        assertTrue(AppLock.tryPin("8146") is Keyring.Result.Ok)
        assertTrue(runCatching { again.read(b, 0, 1) }.isFailure); again.close()
    }

    @Test fun vlcReaderReopensAtSeekOffsetsAndDoesNotSurviveRelock() {
        val file = encrypted("movie.mkv")
        val access = PlaybackAccess(setOf(file.absolutePath))
        SeqReader(file.length()) { PrivatePlayback(file, access) }.use { r ->
            val output = ByteArray(1024)
            for (at in listOf(0, 32760, 2048)) {
                assertEquals(output.size, r.read(at.toLong(), output, output.size))
                assertArrayEquals(bytes.copyOfRange(at, at + output.size), output)
            }
            AppLock.lock()
            assertTrue(AppLock.tryPin("8146") is Keyring.Result.Ok)
            assertTrue(runCatching { r.read(0, output, output.size) }.isFailure)
        }
    }

    @Test fun privateFileSealsWithoutEverReadingTheSparseMarkerAsPlaintext() {
        val file = encrypted("sample.mp4")
        val item = Vault.add(ctx, file)
        assertTrue(PrivateDisk.destroy(file) == true)
        Vault.reader(ctx, item).use { r ->
            val output = ByteArray(bytes.size)
            assertEquals(output.size, r.read(0, output, 0, output.size))
            assertArrayEquals(bytes, output)
        }
        assertTrue(Vault.remove(ctx, item))
    }
}
