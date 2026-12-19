package com.anytech.simp.privileged.adb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * Minimal pure-JVM RFC 5280 ASN.1 DER X.509v3 self-signed RSA certificate generator.
 * Replaces `org.bouncycastle:bcpkix` (~6 MB) for Android Wireless-ADB TLS client auth.
 */
internal object X509SelfSignedCert {
    // OID 1.2.840.113549.1.1.11 (sha256WithRSAEncryption)
    private val OID_SHA256_WITH_RSA = byteArrayOf(
        0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b,
    )

    // OID 2.5.4.3 (id-at-commonName)
    private val OID_COMMON_NAME = byteArrayOf(0x55, 0x04, 0x03)

    // OID 2.5.29.19 (id-ce-basicConstraints)
    private val OID_BASIC_CONSTRAINTS = byteArrayOf(0x55, 0x1d, 0x13)

    fun generate(
        publicKey: PublicKey,
        privateKey: PrivateKey,
        commonName: String = "00",
    ): X509Certificate {
        val spkiDer = requireNotNull(publicKey.encoded) { "PublicKey has no X.509 SPKI encoding" }
        val sigAlgId = derSequence(derOid(OID_SHA256_WITH_RSA), derNull())
        val x500Name = buildCommonName(commonName)

        // Validity: 1970-01-01T00:00:00Z .. 2048-01-01T00:00:00Z (RFC 5280 UTCTime range 1950..2049)
        val validity = derSequence(
            derUtcTime("700101000000Z"),
            derUtcTime("480101000000Z"),
        )

        // X.509v3 BasicConstraints extension (cA = FALSE, non-critical -> empty SEQUENCE)
        val basicConstraintsExt = derSequence(
            derOid(OID_BASIC_CONSTRAINTS),
            derOctetString(derSequence()),
        )
        val extensions = derExplicitTag(3, derSequence(basicConstraintsExt))

        val tbsCertificate = derSequence(
            derExplicitTag(0, derSmallInt(2)), // version v3 (integer 2)
            derSmallInt(1),                    // serialNumber = 1
            sigAlgId,
            x500Name,                          // issuer
            validity,
            x500Name,                          // subject
            spkiDer,                           // subjectPublicKeyInfo (already DER)
            extensions,
        )

        val signatureBytes = Signature.getInstance("SHA256withRSA").run {
            initSign(privateKey)
            update(tbsCertificate)
            sign()
        }

        val certDer = derSequence(
            tbsCertificate,
            sigAlgId,
            derBitString(signatureBytes),
        )

        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        cert.verify(publicKey)
        return cert
    }

    private fun buildCommonName(cn: String): ByteArray {
        val attrTypeAndValue = derSequence(
            derOid(OID_COMMON_NAME),
            derUtf8String(cn),
        )
        return derSequence(derSet(attrTypeAndValue))
    }

    private fun derSmallInt(value: Int): ByteArray {
        require(value in 0..127)
        return derTag(0x02, byteArrayOf(value.toByte()))
    }

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derOid(encodedBody: ByteArray): ByteArray = derTag(0x06, encodedBody)

    private fun derUtf8String(value: String): ByteArray =
        derTag(0x0c, value.toByteArray(StandardCharsets.UTF_8))

    private fun derUtcTime(value: String): ByteArray =
        derTag(0x17, value.toByteArray(StandardCharsets.US_ASCII))

    private fun derOctetString(content: ByteArray): ByteArray = derTag(0x04, content)

    private fun derBitString(bits: ByteArray): ByteArray {
        val payload = ByteArray(1 + bits.size)
        payload[0] = 0x00 // 0 unused bits
        bits.copyInto(payload, destinationOffset = 1)
        return derTag(0x03, payload)
    }

    private fun derSequence(vararg elements: ByteArray): ByteArray =
        derTag(0x30, concat(*elements))

    private fun derSet(vararg elements: ByteArray): ByteArray =
        derTag(0x31, concat(*elements))

    private fun derExplicitTag(tagNumber: Int, inner: ByteArray): ByteArray =
        derTag(0xa0 or (tagNumber and 0x1f), inner)

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        writeDerLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeDerLength(out: ByteArrayOutputStream, length: Int) {
        require(length >= 0)
        if (length < 0x80) {
            out.write(length)
            return
        }
        var tmp = length
        val bytes = ByteArray(4)
        var count = 0
        while (tmp > 0) {
            bytes[3 - count] = (tmp and 0xff).toByte()
            tmp = tmp ushr 8
            count++
        }
        out.write(0x80 or count)
        out.write(bytes, 4 - count, count)
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        var total = 0
        for (p in parts) total += p.size
        val out = ByteArray(total)
        var pos = 0
        for (p in parts) {
            p.copyInto(out, pos)
            pos += p.size
        }
        return out
    }
}
