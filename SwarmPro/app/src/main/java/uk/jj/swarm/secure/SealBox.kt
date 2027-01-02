// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Swarm Pro 1.4: lets Swarm Pro lock something into the vault while it is locked itself.
 *
 * The vault has a public key that anything may seal to, kept in the open, and a private key that is stored
 * encrypted with the vault key, so only an unlocked Swarm Pro can open what was sealed. Auto-seal uses it to
 * lock away each finished download's own key and details when the download finishes behind the lock screen.
 * (P-256 key agreement with a fresh key for every seal, HKDF-SHA256, AES-256-GCM. The same construction as
 * Password Vault's sealed box.)
 */
object SealBox {
    private const val INFO = "swarmpro/sealbox/v1"
    private fun pubFile(ctx: Context) = File(ctx.applicationContext.filesDir, "secure/sealbox.pub")
    private fun keyFile(ctx: Context) = File(ctx.applicationContext.filesDir, "secure/sealbox.key")

    /** The public key, or null before the first unlock on 1.4. */
    fun publicKey(ctx: Context): ByteArray? = try { pubFile(ctx).takeIf { it.isFile && keyFile(ctx).isFile }?.readBytes() } catch (e: Exception) { null }
    fun ready(ctx: Context): Boolean = publicKey(ctx) != null

    /** Makes the key pair if there isn't one yet. Needs Swarm Pro unlocked. */
    @Synchronized fun ensure(ctx: Context) {
        if (ready(ctx)) return
        val k = Keyring.key()
        try {
            val g = KeyPairGenerator.getInstance("EC"); g.initialize(ECGenParameterSpec("secp256r1"))
            val kp = g.generateKeyPair()
            val priv = kp.private.encoded
            try {
                Crypto.atomicWrite(keyFile(ctx), Crypto.gcmEncrypt(priv, k, "swarmpro-sealbox-key"))
                Crypto.atomicWrite(pubFile(ctx), kp.public.encoded)
            } finally { priv.fill(0) }
        } finally { k.fill(0) }
    }

    /** Removes the key pair (app lock turned off, or erased). */
    @Synchronized fun wipe(ctx: Context) {
        for (file in listOf(keyFile(ctx), pubFile(ctx))) {
            check(!file.exists() || file.delete())
            check(!file.exists())
        }
    }

    private fun hkdf(ikm: ByteArray, info: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256")); val prk = mac.doFinal(ikm)
        // 1.9.9: no copy of what the key is made from is left in memory.
        ikm.fill(0)
        return WipeableKey(prk, "HmacSHA256").use { k ->
            mac.init(k); mac.update(info.toByteArray(Charsets.UTF_8)); mac.update(1.toByte())
            mac.doFinal().also { prk.fill(0) }
        }
    }

    /** Seals [plain] to the vault's public key. [label] says what it is, and must be given again to open it. */
    fun seal(pub: ByteArray, plain: ByteArray, label: String): ByteArray {
        val kf = KeyFactory.getInstance("EC")
        val recipient = kf.generatePublic(X509EncodedKeySpec(pub))
        val g = KeyPairGenerator.getInstance("EC"); g.initialize(ECGenParameterSpec("secp256r1"))
        val eph = g.generateKeyPair()
        val ka = KeyAgreement.getInstance("ECDH"); ka.init(eph.private); ka.doPhase(recipient, true)
        val shared = ka.generateSecret()
        val ephPub = eph.public.encoded
        val key = hkdf(shared + ephPub, INFO); shared.fill(0)
        val out = ByteArrayOutputStream()
        try { DataOutputStream(out).use { it.writeShort(ephPub.size); it.write(ephPub); it.write(Crypto.gcmEncrypt(plain, key, "swarmpro-sealbox:$label")) } } finally { key.fill(0) }
        return out.toByteArray()
    }

    /** Opens something sealed with [seal]. [vaultKey] is the vault key (Swarm Pro unlocked). Throws if it doesn't open. */
    fun open(ctx: Context, vaultKey: ByteArray, blob: ByteArray, label: String): ByteArray {
        val priv = Crypto.gcmDecrypt(keyFile(ctx).readBytes(), vaultKey, "swarmpro-sealbox-key")
        try {
            val din = DataInputStream(blob.inputStream())
            val n = din.readUnsignedShort(); require(n in 32..512) { "Sealed record is damaged" }
            val ephPub = ByteArray(n).also { din.readFully(it) }
            val rest = din.readBytes()
            val kf = KeyFactory.getInstance("EC")
            val ka = KeyAgreement.getInstance("ECDH"); ka.init(kf.generatePrivate(PKCS8EncodedKeySpec(priv))); ka.doPhase(kf.generatePublic(X509EncodedKeySpec(ephPub)), true)
            val shared = ka.generateSecret()
            val key = hkdf(shared + ephPub, INFO); shared.fill(0)
            try { return Crypto.gcmDecrypt(rest, key, "swarmpro-sealbox:$label") } finally { key.fill(0) }
        } finally { priv.fill(0) }
    }
}
