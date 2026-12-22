// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uk.jj.swarm.secure.*
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID

/** An in-memory Keystore stand-in exercises application behaviour in Robolectric. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VaultItemDeletion19Test {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext<Application>()
    private val dir get() = Vault.root(ctx)
    private val bytes = "A private synthetic fixture".toByteArray()
    private fun source() = File(ctx.filesDir, "sample.txt").apply { writeBytes(bytes) }
    private fun record(id: String, ext: String) = File(dir, "$id.$ext")

    @Before fun init() {
        Crypto.testChipBroken = false
        Prefs.init(ctx)
        AppLock.init(ctx)
        Keyring.testKdf = listOf(Argon2.Params(256, 1, 1))
        AppLock.turnOn("4182")
    }
    @After fun tearDown() {
        Crypto.testChipBroken = false
        Vault.wipe(ctx)
        Keyring.destroy()
    }

    private fun checkContents(item: Vault.Item) {
        val b = ByteArray(bytes.size)
        Vault.reader(ctx, item).use { assertEquals(b.size, it.read(0, b, 0, b.size)) }
        assertArrayEquals(bytes, b)
    }

    @Test fun manualDeletionRevokesCachedReadersAndOnlyMatchingShares() {
        val a = Vault.add(ctx, source())
        val other = Vault.add(ctx, source())
        assertTrue(VaultItemKeys.exists(a.id))
        val saved = listOf("data", "meta").associateWith { record(a.id, it).readBytes() }
        val share = ExpiringShareProvider.mint(ctx, a)
        val secondShare = ExpiringShareProvider.mint(ctx, a)
        val kept = ExpiringShareProvider.mint(ctx, other)
        val provider = ExpiringShareProvider()
        Vault.reader(ctx, a).use { r ->
            assertEquals(1, r.read(0, ByteArray(1), 0, 1))
            assertTrue(Vault.remove(ctx, a, wipeBody = false))
            assertTrue(runCatching { r.read(0, ByteArray(1), 0, 1) }.exceptionOrNull() is IOException)
        }
        assertFalse(VaultItemKeys.exists(a.id))
        assertTrue(VaultItemKeys.exists(other.id))
        assertNull(provider.getType(share))
        assertNull(provider.getType(secondShare))
        assertNotNull(provider.getType(kept))
        assertTrue(runCatching { ExpiringShareProvider.mint(ctx, a) }.isFailure)
        assertTrue(dir.listFiles()!!.none { it.name.startsWith(a.id) })
        saved.forEach { (ext, data) -> record(a.id, ext).writeBytes(data) }
        assertNull(Vault.find(ctx, a.id))
        assertTrue(runCatching { Vault.reader(ctx, a).close() }.isFailure)
        assertFalse(VaultItemKeys.exists(a.id))
        checkContents(other)
    }

    @Test fun lockedAutoSealKeepsItsOwnKeyThroughAdoptionAndPinChange() {
        val manual = Vault.add(ctx, source())
        AppLock.lock()
        val id = Vault.addBoxed(ctx, source())
        val box = record(id, "box").readBytes()
        val body = record(id, "data").readBytes()
        assertTrue(VaultItemKeys.exists(id))
        assertTrue(AppLock.tryPin("4182") is Keyring.Result.Ok)
        val auto = Vault.list(ctx).single { it.id == id }
        assertTrue(auto.autoSealed)
        assertFalse(Vault.list(ctx).single { it.id == manual.id }.autoSealed)
        assertTrue(Vault.setFolder(ctx, auto, "My folder"))
        AppLock.changePin("3981")
        AppLock.lock()
        assertTrue(AppLock.tryPin("3981") is Keyring.Result.Ok)
        assertEquals("My folder", Vault.find(ctx, id)?.folder)
        checkContents(auto)
        checkContents(manual)
        assertTrue(Vault.remove(ctx, auto))
        assertFalse(VaultItemKeys.exists(id))
        record(id, "box").writeBytes(box)
        record(id, "data").writeBytes(body)
        assertEquals(0, Vault.adopt(ctx))
        assertNull(Vault.find(ctx, id))
        assertFalse(VaultItemKeys.exists(id))
        checkContents(manual)
    }

    @Test fun failureIsReportedAndTheNextUnlockCompletesAnInterruptedDelete() {
        val item = Vault.add(ctx, source())
        Crypto.testChipBroken = true
        try {
            assertFalse(Vault.remove(ctx, item))
            assertTrue(VaultItemKeys.exists(item.id))
            assertTrue(record(item.id, "delete").isFile)
            assertTrue(record(item.id, "data").isFile)
        } finally { Crypto.testChipBroken = false }
        assertNull(Vault.find(ctx, item.id))
        AppLock.lock()
        assertTrue(AppLock.tryPin("4182") is Keyring.Result.Ok)
        assertFalse(VaultItemKeys.exists(item.id))
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun wipeSweepsOrphansBoxesAndInterruptedDeletionsEvenWhenLocked() {
        val a = Vault.add(ctx, source())
        val orphan = UUID.randomUUID().toString()
        VaultItemKeys.create(orphan)
        record(a.id, "delete").writeBytes(byteArrayOf(1))
        VaultItemKeys.destroy(a.id)
        AppLock.lock()
        val b = Vault.addBoxed(ctx, source())
        Crypto.testChipBroken = true
        try { assertTrue(runCatching { Vault.wipe(ctx) }.isFailure) }
        finally { Crypto.testChipBroken = false }
        Vault.wipe(ctx)
        for (id in listOf(a.id, b, orphan)) assertFalse(VaultItemKeys.exists(id))
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun keystoreFailureCannotDowngradeNewFilesOrOverwriteExistingOnes() {
        val source = source()
        val first = Vault.add(ctx, source)
        assertTrue(runCatching { Vault.addBoxed(ctx, source, id = first.id) }.isFailure)
        Crypto.testChipBroken = true
        try {
            assertTrue(runCatching { Vault.add(ctx, source) }.isFailure)
            assertTrue(runCatching { Vault.addBoxed(ctx, source) }.isFailure)
        } finally { Crypto.testChipBroken = false }
        assertArrayEquals(bytes, source.readBytes())
        assertEquals(2, dir.listFiles()!!.size)
        checkContents(first)
    }

    @Test fun interruptedSealCleanupLeavesCommittedKeysAndTheirSourcesUntouched() {
        val committed = Vault.add(ctx, source())
        val id = UUID.randomUUID().toString()
        VaultItemKeys.create(id)
        record(id, "partial").writeBytes(byteArrayOf(1))
        record(id, "meta").writeBytes(byteArrayOf(2))
        AppLock.lock()
        assertTrue(AppLock.tryPin("4182") is Keyring.Result.Ok)
        assertFalse(VaultItemKeys.exists(id))
        assertFalse(record(id, "partial").exists())
        assertFalse(record(id, "meta").exists())
        assertTrue(VaultItemKeys.exists(committed.id))
        checkContents(committed)
    }

    @Test fun legacyManualAndBoxedItemsReadAndOverwriteBeforeUnlink() {
        val master = Keyring.key()
        try {
            for (boxed in listOf(false, true)) {
                val id = UUID.randomUUID().toString()
                val key = if (boxed) Crypto.random(32) else master
                val meta = JSONObject().put("name", "old.txt").put("size", bytes.size)
                if (boxed) meta.put("fk", Base64.encodeToString(key, Base64.NO_WRAP))
                val plain = meta.toString().toByteArray()
                if (boxed) record(id, "box").writeBytes(SealBox.seal(SealBox.publicKey(ctx)!!, plain, id))
                else record(id, "meta").writeBytes(Crypto.gcmEncrypt(plain, master, "$id/meta"))
                DataOutputStream(record(id, "data").outputStream()).use { output ->
                    output.writeInt(bytes.size)
                    output.write(Crypto.gcmEncrypt(bytes, key, "$id/body/0/${bytes.size}"))
                    output.writeInt(0)
                    output.write(Crypto.gcmEncrypt(ByteArray(0), key, "$id/body/1/0"))
                }
                if (boxed) assertEquals(1, Vault.adopt(ctx))
                val item = Vault.list(ctx).single()
                assertEquals(boxed, item.autoSealed)
                assertTrue(Vault.setFolder(ctx, item, "Old"))
                checkContents(item)
                assertFalse(VaultItemKeys.exists(id))
                RandomAccessFile(record(id, "data"), "r").use { fd ->
                    val oldLength = fd.length().toInt()
                    assertTrue(Vault.remove(ctx, item, wipeBody = false))
                    val overwritten = ByteArray(oldLength)
                    fd.readFully(overwritten)
                    assertTrue(overwritten.all { it.toInt() == 0 })
                }
                assertTrue(dir.listFiles()!!.isEmpty())
            }
        } finally { master.fill(0) }
    }
}
