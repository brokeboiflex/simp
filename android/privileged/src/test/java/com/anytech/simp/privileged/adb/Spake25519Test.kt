package com.anytech.simp.privileged.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.nio.charset.StandardCharsets

class Spake25519Test {
    private val clientName = AdbPairingCrypto.CLIENT_NAME
    private val serverName = AdbPairingCrypto.SERVER_NAME

    @Test
    fun boringSslMaskPointsAndBasePointSatisfyCurveInvariants() {
        assertArrayEquals(
            Spake25519.hexToBytes(Spake25519.BORINGSSL_M_HEX),
            Spake25519.encodePoint(Spake25519.POINT_M),
        )
        assertArrayEquals(
            Spake25519.hexToBytes(Spake25519.BORINGSSL_N_HEX),
            Spake25519.encodePoint(Spake25519.POINT_N),
        )
        assertFalse(Spake25519.POINT_M.isSmallOrder())
        assertFalse(Spake25519.POINT_N.isSmallOrder())
        assertFalse(Spake25519.BASE_POINT.isSmallOrder())

        // Prime-order subgroup check: L * B == identity.
        assertTrue(Spake25519.scalarMult(Spake25519.BASE_POINT, Spake25519.L).isIdentity())
    }

    @Test
    fun passwordScalarCofactorInvariantClearsLowThreeBitsAcrossAllResidues() {
        val seenResidues = HashSet<Int>()
        val eightL = Spake25519.L.shiftLeft(3)
        val twoPow256 = BigInteger.ONE.shiftLeft(256)
        for (i in 0 until 256) {
            val hash = Spake25519.sha512("pin-$i".toByteArray(StandardCharsets.UTF_8))
            val rawResidue = Spake25519.fromLittleEndianUnsigned(hash).mod(Spake25519.L).and(BigInteger.valueOf(7)).toInt()
            seenResidues.add(rawResidue)

            val scalar = Spake25519.computePasswordScalar(hash, disableHack = false)
            assertEquals("Low 3 cofactor bits must be 0 for i=$i", BigInteger.ZERO, scalar.and(BigInteger.valueOf(7)))
            assertTrue("Scalar must remain < 8*L", scalar < eightL)
            assertTrue("Scalar must fit in 256 bits", scalar < twoPow256)
        }
        assertEquals("Test inputs must exercise all 8 mod-8 residues", 8, seenResidues.size)
    }

    @Test
    fun aliceAndBobDeriveIdenticalSharedKeysIncludingBoringSslCompatModes() {
        val password = "482915-exported-tls-material".toByteArray(StandardCharsets.UTF_8)
        repeat(12) {
            val alice = Spake25519(Spake25519.Role.ALICE, clientName, serverName)
            val bob = Spake25519(Spake25519.Role.BOB, serverName, clientName)
            val aliceMsg = alice.generateMessage(password)
            val bobMsg = bob.generateMessage(password)
            assertEquals(32, aliceMsg.size)
            assertEquals(32, bobMsg.size)

            val aliceKey = alice.processMessage(bobMsg)
            val bobKey = bob.processMessage(aliceMsg)
            assertNotNull(aliceKey)
            assertNotNull(bobKey)
            assertEquals(64, aliceKey!!.size)
            assertArrayEquals(aliceKey, bobKey)
        }

        // BoringSSL OldAlice / OldBob compatibility checks
        for ((oldAlice, oldBob) in listOf(true to false, false to true)) {
            repeat(5) {
                val alice = Spake25519(
                    role = Spake25519.Role.ALICE,
                    myName = clientName,
                    theirName = serverName,
                    disablePasswordScalarHack = oldAlice,
                )
                val bob = Spake25519(
                    role = Spake25519.Role.BOB,
                    myName = serverName,
                    theirName = clientName,
                    disablePasswordScalarHack = oldBob,
                )
                val aMsg = alice.generateMessage(password)
                val bMsg = bob.generateMessage(password)
                val aKey = alice.processMessage(bMsg)
                val bKey = bob.processMessage(aMsg)
                assertNotNull(aKey)
                assertNotNull(bKey)
                assertArrayEquals(aKey, bKey)
            }
        }
    }

    @Test
    fun wrongPasswordAndWrongNamesNeverMatch() {
        val alice = Spake25519(Spake25519.Role.ALICE, clientName, serverName)
        val bob = Spake25519(Spake25519.Role.BOB, serverName, clientName)
        val aMsg = alice.generateMessage("123456".toByteArray(StandardCharsets.UTF_8))
        val bMsg = bob.generateMessage("654321".toByteArray(StandardCharsets.UTF_8))
        val aKey = alice.processMessage(bMsg)
        val bKey = bob.processMessage(aMsg)
        assertNotNull(aKey)
        assertNotNull(bKey)
        assertFalse(aKey!!.contentEquals(bKey!!))

        val aliceWrongPeer = Spake25519(Spake25519.Role.ALICE, clientName, "charlie".toByteArray())
        val bobWrongPeer = Spake25519(Spake25519.Role.BOB, serverName, "charlie".toByteArray())
        val pw = "123456".toByteArray(StandardCharsets.UTF_8)
        val am2 = aliceWrongPeer.generateMessage(pw)
        val bm2 = bobWrongPeer.generateMessage(pw)
        val ak2 = aliceWrongPeer.processMessage(bm2)
        val bk2 = bobWrongPeer.processMessage(am2)
        assertNotNull(ak2)
        assertNotNull(bk2)
        assertFalse(ak2!!.contentEquals(bk2!!))
    }

    @Test
    fun everyCorruptedMessageBitFailsOrMismatches() {
        val pw = "907314".toByteArray(StandardCharsets.UTF_8)
        for (bit in 0 until (8 * Spake25519.PUBLIC_MSG_SIZE)) {
            val alice = Spake25519(Spake25519.Role.ALICE, clientName, serverName)
            val bob = Spake25519(Spake25519.Role.BOB, serverName, clientName)
            val corruptedAliceMsg = alice.generateMessage(pw)
            val bobMsg = bob.generateMessage(pw)
            corruptedAliceMsg[bit / 8] = (corruptedAliceMsg[bit / 8].toInt() xor (1 shl (bit and 7))).toByte()

            val aliceKey = alice.processMessage(bobMsg)
            val bobKey = bob.processMessage(corruptedAliceMsg)
            val matched = aliceKey != null && bobKey != null && aliceKey.contentEquals(bobKey)
            assertFalse("SPAKE2 key matched after flipping bit $bit", matched)
        }
    }

    @Test
    fun rejectsMalformedNonCanonicalOffCurveAndSmallOrderPoints() {
        val pw = "112233".toByteArray(StandardCharsets.UTF_8)

        // Wrong lengths
        val s0 = Spake25519(Spake25519.Role.ALICE, clientName, serverName).apply { generateMessage(pw) }
        assertNull(s0.processMessage(ByteArray(0)))
        assertNull(s0.processMessage(ByteArray(31)))
        assertNull(s0.processMessage(ByteArray(33)))

        // Non-canonical -0: y = 1 (x = 0) with sign bit set
        val negZero = ByteArray(32).apply {
            this[0] = 0x01
            this[31] = 0x80.toByte()
        }
        assertNull(Spake25519.decodePoint(negZero))

        // Non-canonical y >= p (e.g. y = p and y = 2^255 - 1)
        val yEqP = Spake25519.toLittleEndian32(Spake25519.P)
        assertNull(Spake25519.decodePoint(yEqP))
        val yMax = ByteArray(32) { 0xff.toByte() }.apply { this[31] = 0x7f }
        assertNull(Spake25519.decodePoint(yMax))

        // Identity point (0, 1) and order-2 point (0, -1) are small-order and must be rejected by processMessage.
        val identityEncoded = Spake25519.encodePoint(Spake25519.IDENTITY)
        val order2Encoded = Spake25519.toLittleEndian32(Spake25519.P.subtract(BigInteger.ONE))
        // Order-4 points: y = 0, x = +-sqrt(-1)
        val order4Plus = ByteArray(32)
        if (Spake25519.SQRTM1.testBit(0)) order4Plus[31] = 0x80.toByte()
        val order4Minus = ByteArray(32)
        if (!Spake25519.SQRTM1.testBit(0)) order4Minus[31] = 0x80.toByte()

        for (smallOrder in listOf(identityEncoded, order2Encoded, order4Plus, order4Minus)) {
            val decoded = Spake25519.decodePoint(smallOrder)
            assertNotNull("Expected valid curve point before small-order rejection", decoded)
            assertTrue(decoded!!.isSmallOrder())

            val session = Spake25519(Spake25519.Role.ALICE, clientName, serverName)
            session.generateMessage(pw)
            assertNull("Small-order point must be rejected", session.processMessage(smallOrder))
        }

        // Off-curve y (y = 2 has u/v non-square on Ed25519)
        val offCurve = ByteArray(32).apply { this[0] = 0x02 }
        assertNull("Off-curve y=2 must be rejected", Spake25519.decodePoint(offCurve))
    }
}
