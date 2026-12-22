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
