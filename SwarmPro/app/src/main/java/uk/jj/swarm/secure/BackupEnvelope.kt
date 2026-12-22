// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Portable manual backup version 1. The device and vault keys are never exported. */
internal object BackupEnvelope {
    private val header = "SWPBAK01".toByteArray(Charsets.US_ASCII)
    private const val CONTEXT = "swarmpro-manual-backup/SWPBAK01"
    private const val SALT = 16
    private const val OVERHEAD = 8 + SALT + 12 + 16
    const val LIMIT = 16 * 1024 * 1024

    private inline fun <T> useKey(password: CharArray, salt: ByteArray, block: (ByteArray) -> T): T {
        require(password.size in 12..128)
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
            finally { spec.clearPassword() }
        return try { block(key) } finally { key.fill(0) }
    }

    fun seal(clear: ByteArray, password: CharArray): ByteArray {
        require(clear.size in 1..LIMIT-OVERHEAD)
        val salt = Crypto.random(SALT)
        return useKey(password, salt) { header + salt + Crypto.gcmEncrypt(clear, it, CONTEXT) }
    }

    fun open(input: ByteArray, password: CharArray): ByteArray {
        require(input.size in (OVERHEAD + 1)..LIMIT && input.copyOfRange(0, header.size).contentEquals(header))
        val start = header.size + SALT
        val salt = input.copyOfRange(header.size, start)
        return useKey(password, salt) {
            Crypto.gcmDecrypt(input.copyOfRange(start, input.size), it, CONTEXT)
        }
    }
}
