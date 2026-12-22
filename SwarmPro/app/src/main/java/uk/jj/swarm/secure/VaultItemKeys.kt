// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Each new vault item gets a separate, non-exportable Android Keystore key. It wraps
 * a random content key AND the identifying metadata. The result is protected again
 * by the unlocked vault key or by SealBox while locked. PIN changes need no rewrap.
 * A read never creates a key. There is no file-based fallback on a device.
 */
internal object VaultItemKeys {
    private const val PREFIX = "swarmpro-vault-item-1-"
    private val marker = "SWPITEM1".toByteArray(Charsets.US_ASCII)
    private val simulated = mutableMapOf<String, ByteArray>() // Robolectric, process memory only
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun alias(id: String): String {
        require(validId(id))
        return PREFIX + id
    }
    fun validId(id: String) = id.length == 36 && runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)

    @Synchronized fun exists(id: String): Boolean {
        val name = alias(id)
        return if (Crypto.testRun) simulated.containsKey(name) else store().containsAlias(name)
    }

    @Synchronized fun create(id: String) {
        val name = alias(id)
        check(!exists(id)) { "This vault key already exists" }
        if (Crypto.testRun) {
            check(!Crypto.testChipBroken) { "Test Keystore unavailable" }
            simulated[name] = Crypto.random(32)
        } else {
            // Background auto-seal must work while the screen is locked.
            val spec = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(spec)
                generateKey()
            }
        }
    }

    @Synchronized private fun existingKey(id: String): SecretKey {
        val name = alias(id)
        if (Crypto.testRun) {
            check(!Crypto.testChipBroken)
            return SecretKeySpec(checkNotNull(simulated[name]) { "Missing vault key" }, "AES")
        }
        return checkNotNull(store().getKey(name, null) as? SecretKey) { "Missing vault key" }
    }

    fun wrapped(record: ByteArray) = record.size >= marker.size && marker.indices.all { marker[it] == record[it] }

    /** Bind the key format and the item identity to the GCM tag. Verify before publishing. */
    fun wrap(id: String, bytes: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, existingKey(id))
        c.updateAAD(marker + id.toByteArray(Charsets.US_ASCII))
        require(c.iv.size == 12)
        val result = marker + c.iv + c.doFinal(bytes)
        val checked = open(id, result)
        try { check(MessageDigest.isEqual(bytes, checked)) } finally { checked.fill(0) }
        return result
    }

    fun open(id: String, record: ByteArray): ByteArray {
        require(wrapped(record) && record.size > marker.size + 28 + 32)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, existingKey(id), GCMParameterSpec(128, record, marker.size, 12))
        c.updateAAD(marker + id.toByteArray(Charsets.US_ASCII))
        val offset = marker.size + 12
        return c.doFinal(record, offset, record.size - offset)
    }

    /** Absence is idempotent after a crash between key destruction and file cleanup. */
    @Synchronized fun destroy(id: String) {
        val name = alias(id)
        if (Crypto.testRun) {
            check(!Crypto.testChipBroken) { "Test Keystore unavailable" }
            simulated.remove(name)?.fill(0)
        } else deleteAndCheck(name)
        check(!exists(id)) { "Could not delete vault key" }
    }

    /** Also covers keys left without a record by interruption while writing or deleting. */
    @Synchronized fun destroyAll() {
        if (Crypto.testRun) {
            check(!Crypto.testChipBroken)
            simulated.values.forEach { it.fill(0) }
            simulated.clear()
        } else {
            val keys = store()
            keys.aliases().toList().filter { it.startsWith(PREFIX) }.forEach { deleteAndCheck(it) }
            check(store().aliases().toList().none { it.startsWith(PREFIX) }) { "Some vault keys remain" }
        }
    }

    /** Check with a newly opened Keystore after deletion. Do not swallow provider failures. */
    fun deleteAndCheck(name: String) {
        val keys = store()
        if (keys.containsAlias(name)) keys.deleteEntry(name)
        val after = store()
        check(!after.containsAlias(name) && after.getKey(name, null) == null) { "Keystore deletion failed" }
    }
}
