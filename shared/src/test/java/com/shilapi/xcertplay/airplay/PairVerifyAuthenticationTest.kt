package com.shilapi.xcertplay.airplay

import org.junit.Assert.*
import org.junit.Test

/** Pure handshake state tests. The session wire tests separately prove the M4 publication point. */
class PairVerifyAuthenticationTest {
    @Test fun m2AndSuccessfulM3KeepAllBusinessGettersPrivateUntilCommit() {
        val h = Handshake()
        h.begin()
        h.assertRevoked()
        assertNull(h.verify.pendingControlKeys)
        h.finish()
        h.assertRevoked()
        assertNotNull(h.verify.pendingControlKeys)
        h.verify.commitAuthentication()
        assertTrue(h.verify.isVerified)
        assertEquals("controller", h.verify.verifiedControllerId)
        assertArrayEquals(h.shared, h.verify.shared)
        val secret = h.verify.shared!!; secret.fill(0)
        assertArrayEquals(h.shared, h.verify.shared)
    }

    @Test fun newM1RevokesCommittedIdentitySecretAndKeys() {
        val h = Handshake()
        h.begin(); h.finish(); h.verify.commitAuthentication()
        h.begin()
        h.assertRevoked()
        assertNull(h.verify.pendingControlKeys)
        h.finish(); h.verify.commitAuthentication()
        assertTrue(h.verify.isVerified)
    }

    @Test fun everyBadStateAndMalformedTlvRevokesBothPendingAndCommittedResults() {
        val failures = listOf(
            byteArrayOf(6), // truncated header, not just an absent state
            byteArrayOf(6, 2, 3), // truncated value
            Tlv8Codec.encode(listOf(Tlv8Item(6, byteArrayOf(9)))),
            Tlv8Codec.encode(listOf(Tlv8Item(6, byteArrayOf(3)), Tlv8Item(5, ByteArray(32)))),
        )
        for (commit in listOf(false, true)) for (failure in failures) {
            val h = Handshake()
            h.begin(); h.finish()
            if (commit) h.verify.commitAuthentication()
            assertNotNull(Tlv8Codec.decode(h.verify.handle(failure))[7])
            h.assertRevoked()
            assertNull(h.verify.pendingControlKeys)
            // Failure cannot reuse the previous exchange's M3.
            assertNotNull(Tlv8Codec.decode(h.verify.handle(h.m3))[7])
            h.begin(); h.finish(); h.verify.commitAuthentication()
            assertTrue(h.verify.isVerified)
            h.verify.clear(); h.assertRevoked()
        }
    }

    @Test fun malformedTailCannotAuthenticateAnOtherwiseValidM3() {
        val h = Handshake()
        h.begin()
        assertNotNull(Tlv8Codec.decode(h.verify.handle(h.m3 + byteArrayOf(1)))[7])
        h.assertRevoked()
        assertNull(h.verify.pendingControlKeys)
    }

    private class Handshake {
        private val controller = AirPlayCrypto.ed25519Generate()
        private val store = PairingStore().apply { save("controller", controller.publicKey) }
        val verify = PairVerify(AirPlayIdentity.generate(), store)
        lateinit var shared: ByteArray
        lateinit var m3: ByteArray

        fun begin() {
            val ephemeral = AirPlayCrypto.x25519Generate()
            val m2 = Tlv8Codec.decode(verify.handle(Tlv8Codec.encode(listOf(
                Tlv8Item(6, byteArrayOf(1)), Tlv8Item(3, ephemeral.publicKey),
            ))))
            assertArrayEquals(byteArrayOf(2), m2[6])
            shared = AirPlayCrypto.x25519Shared(ephemeral.privateKey, m2[3]!!)
            val id = "controller".toByteArray()
            val signature = AirPlayCrypto.ed25519Sign(controller.privateKey,
                concatBytes(ephemeral.publicKey, id, m2[3]!!))
            val key = AirPlayCrypto.hkdfSha512(shared, "Pair-Verify-Encrypt-Salt".asciiBytes(),
                "Pair-Verify-Encrypt-Info".asciiBytes())
            m3 = Tlv8Codec.encode(listOf(Tlv8Item(6, byteArrayOf(3)), Tlv8Item(5,
                AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonceLabel("PV-Msg03"),
                    Tlv8Codec.encode(listOf(Tlv8Item(1, id), Tlv8Item(10, signature)))))))
        }

        fun finish() {
            val m4 = Tlv8Codec.decode(verify.handle(m3))
            assertArrayEquals(byteArrayOf(4), m4[6]); assertNull(m4[7])
        }

        fun assertRevoked() {
            assertFalse(verify.isVerified)
            assertNull(verify.shared)
            assertNull(verify.verifiedControllerId)
            assertNull(verify.controlKeys)
        }
    }
}
