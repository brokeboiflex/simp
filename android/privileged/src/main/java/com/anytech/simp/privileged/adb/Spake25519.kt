package com.anytech.simp.privileged.adb

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Pure-JVM SPAKE2 over Twisted Edwards Curve25519, ported from BoringSSL's
 * `crypto/curve25519/spake25519.cc` (Apache-2.0) for Android 11+ Wireless-ADB pairing.
 */
internal class Spake25519(
    private val role: Role,
    myName: ByteArray,
    theirName: ByteArray,
    private val random: SecureRandom = SecureRandom(),
    internal val disablePasswordScalarHack: Boolean = false,
) {
    enum class Role {
        ALICE,
        BOB,
    }

    private enum class State {
        INIT,
        MSG_GENERATED,
        KEY_GENERATED,
    }

    private val myNameBytes = myName.copyOf()
    private val theirNameBytes = theirName.copyOf()
    private var state = State.INIT
    private var privateScalar: BigInteger = BigInteger.ZERO
    private var passwordScalar: BigInteger = BigInteger.ZERO
    private var passwordHash = ByteArray(0)
    private var myMsg = ByteArray(0)

    fun generateMessage(password: ByteArray): ByteArray {
        check(state == State.INIT) { "SPAKE2 message already generated" }

        val random64 = ByteArray(64)
        var reduced: BigInteger
        do {
            random.nextBytes(random64)
            reduced = fromLittleEndianUnsigned(random64).mod(L)
        } while (reduced == BigInteger.ZERO)

        // Multiply by cofactor 8 (left_shift_3 in BoringSSL spake25519.cc).
        privateScalar = reduced.shiftLeft(3)

        val pPoint = scalarMult(BASE_POINT, privateScalar)

        passwordHash = sha512(password)
        passwordScalar = computePasswordScalar(passwordHash, disablePasswordScalarHack)

        val ownMaskBase = if (role == Role.ALICE) POINT_M else POINT_N
        val mask = scalarMult(ownMaskBase, passwordScalar)
        val pStar = addPoints(pPoint, mask)

        myMsg = encodePoint(pStar)
        state = State.MSG_GENERATED
        return myMsg.copyOf()
    }

    /**
     * Processes the peer's 32-byte SPAKE2 message and returns the 64-byte shared key,
     * or `null` if [theirMsg] is malformed, non-canonical, off-curve, or small-order.
     */
    fun processMessage(theirMsg: ByteArray): ByteArray? {
        if (state != State.MSG_GENERATED || theirMsg.size != PUBLIC_MSG_SIZE) {
            return null
        }

        val qStar = decodePoint(theirMsg) ?: return null
        if (qStar.isSmallOrder()) {
            return null
        }

        val peerMaskBase = if (role == Role.ALICE) POINT_N else POINT_M
        val peerMask = scalarMult(peerMaskBase, passwordScalar)
        val unmasked = subPoints(qStar, peerMask)
        val dhShared = scalarMult(unmasked, privateScalar)
        if (dhShared.isIdentity()) {
            return null
        }
        val dhSharedEncoded = encodePoint(dhShared)

        val transcript = MessageDigest.getInstance("SHA-512")
        if (role == Role.ALICE) {
            updateWithLengthPrefix(transcript, myNameBytes)
            updateWithLengthPrefix(transcript, theirNameBytes)
            updateWithLengthPrefix(transcript, myMsg)
            updateWithLengthPrefix(transcript, theirMsg)
        } else {
            updateWithLengthPrefix(transcript, theirNameBytes)
            updateWithLengthPrefix(transcript, myNameBytes)
            updateWithLengthPrefix(transcript, theirMsg)
            updateWithLengthPrefix(transcript, myMsg)
        }
        updateWithLengthPrefix(transcript, dhSharedEncoded)
        updateWithLengthPrefix(transcript, passwordHash)

        state = State.KEY_GENERATED
        return transcript.digest()
    }

    /** Extended Twisted Edwards coordinates `(X : Y : Z : T)` with `x = X/Z, y = Y/Z, x*y = T/Z`. */
    internal data class ExtPoint(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger,
    ) {
        fun isIdentity(): Boolean =
            x.mod(P) == BigInteger.ZERO && y.mod(P) == z.mod(P)

        fun isSmallOrder(): Boolean {
            val p2 = addPoints(this, this)
            val p4 = addPoints(p2, p2)
            val p8 = addPoints(p4, p4)
            return p8.isIdentity()
        }
    }

    companion object {
        const val PUBLIC_MSG_SIZE = 32
        const val SHARED_KEY_SIZE = 64

        // p = 2^255 - 19
        internal val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

        // l = 2^252 + 27742317777372353535851937790883648493
        internal val L: BigInteger = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))

        // d = -121665 / 121666 mod p
        internal val D: BigInteger = P.subtract(BigInteger.valueOf(121665))
            .multiply(BigInteger.valueOf(121666).modInverse(P))
            .mod(P)

        private val D2: BigInteger = D.shiftLeft(1).mod(P)
        private val TWO: BigInteger = BigInteger.valueOf(2)
        private val SEVEN: BigInteger = BigInteger.valueOf(7)
        private val EXP_P_MINUS_5_OVER_8: BigInteger = P.subtract(BigInteger.valueOf(5)).shiftRight(3)

        // sqrt(-1) mod p = 2^((p - 1) / 4) mod p
        internal val SQRTM1: BigInteger = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

        internal val IDENTITY = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

        // Ed25519 standard basepoint B: y = 4/5 mod p, x positive (even).
        internal val BASE_POINT: ExtPoint = run {
            val by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
            val bx = BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202")
            ExtPoint(bx, by, BigInteger.ONE, bx.multiply(by).mod(P))
        }

        internal const val BORINGSSL_M_HEX = "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"
        internal const val BORINGSSL_N_HEX = "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"

        internal val POINT_M: ExtPoint = checkNotNull(decodePoint(hexToBytes(BORINGSSL_M_HEX))) {
            "Invalid BoringSSL SPAKE2 M constant"
        }
        internal val POINT_N: ExtPoint = checkNotNull(decodePoint(hexToBytes(BORINGSSL_N_HEX))) {
            "Invalid BoringSSL SPAKE2 N constant"
        }

        internal fun sha512(input: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-512").digest(input)

        /**
         * BoringSSL's sequential cofactor-clearing scalar adjustment (`spake25519.cc` lines 318-341):
         * reduces the 64-byte SHA-512 password hash mod `l`, then conditionally adds `l`, `2l`, `4l`
         * sequentially so `(scalar & 7) == 0` and `< 8*l < 2^256`.
         */
        internal fun computePasswordScalar(
            passwordHash64: ByteArray,
            disableHack: Boolean = false,
        ): BigInteger {
            require(passwordHash64.size == 64) { "Expected 64-byte SHA-512 password hash" }
            var s = fromLittleEndianUnsigned(passwordHash64).mod(L)
            if (!disableHack) {
                var order = L
                if (s.testBit(0)) {
                    s = s.add(order)
                }
                order = order.shiftLeft(1)
                if (s.testBit(1)) {
                    s = s.add(order)
                }
                order = order.shiftLeft(1)
                if (s.testBit(2)) {
                    s = s.add(order)
                }
                check(s.and(SEVEN) == BigInteger.ZERO) { "Password scalar cofactor bits were not cleared" }
            }
            return s
        }

        /** Complete 8M extended Twisted Edwards point addition (`a = -1`). */
        internal fun addPoints(p1: ExtPoint, p2: ExtPoint): ExtPoint {
            val a = p1.y.subtract(p1.x).mod(P).multiply(p2.y.subtract(p2.x).mod(P)).mod(P)
            val b = p1.y.add(p1.x).mod(P).multiply(p2.y.add(p2.x).mod(P)).mod(P)
            val c = p1.t.multiply(D2).mod(P).multiply(p2.t).mod(P)
            val d = TWO.multiply(p1.z).mod(P).multiply(p2.z).mod(P)
            val e = b.subtract(a).mod(P)
            val f = d.subtract(c).mod(P)
            val g = d.add(c).mod(P)
            val h = b.add(a).mod(P)
            val x3 = e.multiply(f).mod(P)
            val y3 = g.multiply(h).mod(P)
            val t3 = e.multiply(h).mod(P)
            val z3 = f.multiply(g).mod(P)
            return ExtPoint(x3, y3, z3, t3)
        }

        internal fun negatePoint(p: ExtPoint): ExtPoint = ExtPoint(
            x = if (p.x == BigInteger.ZERO) BigInteger.ZERO else P.subtract(p.x).mod(P),
            y = p.y,
            z = p.z,
            t = if (p.t == BigInteger.ZERO) BigInteger.ZERO else P.subtract(p.t).mod(P),
        )

        internal fun subPoints(p1: ExtPoint, p2: ExtPoint): ExtPoint =
            addPoints(p1, negatePoint(p2))

        internal fun scalarMult(base: ExtPoint, scalar: BigInteger): ExtPoint {
            require(scalar.signum() >= 0) { "Scalar must be non-negative" }
            if (scalar == BigInteger.ZERO) return IDENTITY
            var result = IDENTITY
            for (bit in (scalar.bitLength() - 1) downTo 0) {
                result = addPoints(result, result)
                if (scalar.testBit(bit)) {
                    result = addPoints(result, base)
                }
            }
            return result
        }

        internal fun encodePoint(point: ExtPoint): ByteArray {
            val zInv = point.z.modInverse(P)
            val x = point.x.multiply(zInv).mod(P)
            val y = point.y.multiply(zInv).mod(P)
            val out = toLittleEndian32(y)
            if (x.testBit(0)) {
                out[31] = (out[31].toInt() or 0x80).toByte()
            }
            return out
        }

        /**
         * Strict canonical RFC 8032 / BoringSSL point decoding:
         * rejects `y >= p`, points not on `-x^2 + y^2 = 1 + d*x^2*y^2`, and non-canonical `-0`.
         */
        internal fun decodePoint(bytes: ByteArray): ExtPoint? {
            if (bytes.size != PUBLIC_MSG_SIZE) return null
            val xSign = (bytes[31].toInt() ushr 7) and 1
            val yBytes = bytes.copyOf()
            yBytes[31] = (yBytes[31].toInt() and 0x7f).toByte()
            val y = fromLittleEndianUnsigned(yBytes)
            if (y >= P) return null

            val y2 = y.multiply(y).mod(P)
            val u = y2.subtract(BigInteger.ONE).mod(P)
            val v = D.multiply(y2).add(BigInteger.ONE).mod(P)

            val w = u.multiply(v).mod(P)
            var x = u.multiply(w.modPow(EXP_P_MINUS_5_OVER_8, P)).mod(P)

            val vx2 = v.multiply(x.multiply(x).mod(P)).mod(P)
            if (vx2 != u) {
                if (vx2.add(u).mod(P) != BigInteger.ZERO) {
                    return null
                }
                x = x.multiply(SQRTM1).mod(P)
            }

            if (x == BigInteger.ZERO && xSign == 1) {
                return null
            }
            if ((if (x.testBit(0)) 1 else 0) != xSign) {
                x = P.subtract(x).mod(P)
            }

            // Defensive curve equation verification: -x^2 + y^2 == 1 + d*x^2*y^2 (mod p)
            val x2 = x.multiply(x).mod(P)
            val lhs = y2.subtract(x2).mod(P)
            val rhs = BigInteger.ONE.add(D.multiply(x2).mod(P).multiply(y2)).mod(P)
            if (lhs != rhs) return null

            return ExtPoint(x, y, BigInteger.ONE, x.multiply(y).mod(P))
        }

        private fun updateWithLengthPrefix(digest: MessageDigest, data: ByteArray) {
            var len = data.size.toLong()
            val prefix = ByteArray(8)
            for (i in 0 until 8) {
                prefix[i] = (len and 0xffL).toByte()
                len = len ushr 8
            }
            digest.update(prefix)
            digest.update(data)
        }

        internal fun fromLittleEndianUnsigned(leBytes: ByteArray): BigInteger {
            val be = ByteArray(leBytes.size + 1)
            for (i in leBytes.indices) {
                be[be.size - 1 - i] = leBytes[i]
            }
            return BigInteger(be)
        }

        internal fun toLittleEndian32(value: BigInteger): ByteArray {
            val out = ByteArray(32)
            val be = value.toByteArray()
            var outIdx = 0
            for (i in be.indices.reversed()) {
                if (outIdx >= 32) break
                out[outIdx++] = be[i]
            }
            return out
        }

        internal fun hexToBytes(hex: String): ByteArray {
            require(hex.length % 2 == 0)
            return ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }
}
