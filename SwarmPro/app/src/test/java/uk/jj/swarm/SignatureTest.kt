// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Swarm Pro 1.3 security review: the update check's signature check against the official RFC 8032 test vectors. */
class SignatureTest {
    private fun h(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test fun acceptsGoodAndRefusesForged() {
        val pk1 = h("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val sig1 = h("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b")
        val pk2 = h("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")
        val sig2 = h("92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00")
        assertTrue(Ed25519Verify.verify(pk1, ByteArray(0), sig1))
        assertTrue(Ed25519Verify.verify(pk2, h("72"), sig2))
        assertFalse("wrong message", Ed25519Verify.verify(pk2, h("73"), sig2))
        assertFalse("wrong key", Ed25519Verify.verify(pk1, h("72"), sig2))
        assertFalse("tampered signature", Ed25519Verify.verify(pk2, h("72"), sig2.copyOf().also { it[5] = (it[5].toInt() xor 1).toByte() }))
        assertFalse("short signature", Ed25519Verify.verify(pk2, h("72"), sig2.copyOf(63)))
        // S + L (a second form of the same signature) must be refused
        val big = java.math.BigInteger(1, sig2.copyOfRange(32, 64).reversedArray()).add(java.math.BigInteger.ONE.shiftLeft(252).add(java.math.BigInteger("27742317777372353535851937790883648493")))
        val sBytes = big.toByteArray().reversedArray().copyOf(32)
        assertFalse("non-canonical S", Ed25519Verify.verify(pk2, h("72"), sig2.copyOfRange(0, 32) + sBytes))
    }
}
