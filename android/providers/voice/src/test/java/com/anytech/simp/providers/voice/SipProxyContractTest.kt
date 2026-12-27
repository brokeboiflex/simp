package com.anytech.simp.providers.voice

import com.anytech.simp.providers.voice.vendor.sip.*
import org.junit.Assert.*
import org.junit.Test

class SipProxyContractTest {
    private val invite = SipMessage.parse(
        "INVITE sip:simp@phone SIP/2.0\r\n" +
        "Via: SIP/2.0/TLS proxy;branch=z9hG4bK-proxy\r\n" +
        "v: SIP/2.0/TLS caller;branch=z9hG4bK-caller\r\n" +
        "Record-Route: \"Proxy, one\" <sip:one;lr>, <sip:two;lr>\r\n" +
        "Record-Route: <sip:three;lr>\r\n" +
        "From: <sip:1000@example.org>;tag=caller\r\n" +
        "To: <sip:+48123456789@example.org>\r\n" +
        "Call-ID: dialog\r\nCSeq: 5 INVITE\r\nContent-Length: 0\r\n\r\n"
    )!!

    @Test fun answerUsesOnlyOfferedFormatsWithTheOffersPayloadNumbers() {
        // RFC 3264 6.1. PJSUA offers telephone-event as 120; answering with a
        // fixed 101 made it send DTMF under a number the phone discarded.
        SipBuilder.codecMode = "both"
        val sdp = "v=0\r\no=pbx 1 1 IN IP4 192.0.2.1\r\ns=-\r\nc=IN IP4 192.0.2.1\r\nt=0 0\r\n" +
            "m=audio 42000 RTP/AVP 9 120\r\na=rtpmap:9 G722/8000\r\n" +
            "a=rtpmap:120 telephone-event/8000\r\na=fmtp:120 0-16\r\n"
        val offer = SipMessage.parse(
            "INVITE sip:simp@phone SIP/2.0\r\nVia: SIP/2.0/TLS proxy;branch=z9hG4bK-offer\r\n" +
            "From: <sip:1000@example.org>;tag=caller\r\nTo: <sip:+48123456789@example.org>\r\n" +
            "Call-ID: offer\r\nCSeq: 1 INVITE\r\nContent-Type: application/sdp\r\n" +
            "Content-Length: ${sdp.length}\r\n\r\n$sdp"
        )!!
        val answer = SipMessage.parse(SipBuilder.ok200(offer, "simp", "phone", 5061, localRtpPort = 40000))!!
        val mLine = answer.body.lineSequence().first { it.startsWith("m=audio") }
        assertEquals(listOf("9", "120"), mLine.trim().split(" ").drop(3))
        assertEquals(listOf(9 to "G722/8000", 120 to "telephone-event/8000"), answer.sdpCodecs.toList())
        assertEquals(120, answer.sdpTelephoneEventPt)
    }

    @Test fun responsePreservesEveryViaAndRecordRouteInOrder() {
        // RFC 3261 8.2.6.2, 12.1.1; proxies prepend Via and Record-Route.
        for (response in listOf(
            SipBuilder.ok200(invite, "simp", "phone", 5061),
            SipBuilder.ringing180(invite)
        )) {
            val parsed = SipMessage.parse(response)!!
            assertEquals(invite.vias, parsed.vias)
            assertEquals(invite.recordRoutes, parsed.recordRoutes)
        }
        assertEquals(2, invite.vias.size)
        assertEquals(3, invite.recordRoutes.size)
        assertEquals("+48123456789", invite.dialedNumber)
        assertEquals(invite.vias, SipMessage.parse(SipBuilder.reject(invite, 486, "Busy Here"))!!.vias)
    }

    @Test fun dialogRequestsRetainLooseRoutesAndHandleStrictFirstHop() {
        // RFC 3261 12.2.1.1. A UAC reverses the response Record-Route set.
        val routes = invite.recordRoutes.reversed()
        val ack = SipMessage.parse(SipBuilder.ack("sip:peer@private", null, invite.to, invite.from,
            "dialog", 5, "simp", "phone", 5061, routes))!!
        assertEquals("sip:peer@private", ack.requestUri)
        assertEquals(routes, ack.routes)
        val bye = SipMessage.parse(SipBuilder.bye("sip:peer@private", invite.to, invite.from,
            "dialog", 6, "simp", "phone", 5061, listOf("<sip:strict>", "<sip:loose;lr>")))!!
        assertEquals("sip:strict", bye.requestUri)
        assertEquals(listOf("<sip:loose;lr>", "<sip:peer@private>"), bye.routes)
    }

    @Test fun nonSuccessAckReusesInviteTransactionBranch() {
        // RFC 3261 17.1.1.3, unlike the ACK for a 2xx response.
        val ack = SipMessage.parse(SipBuilder.ack(invite.requestUri!!, invite.via, invite.to,
            invite.from, invite.callId, 5, "simp", "phone", 5061))!!
        assertEquals(invite.via, ack.via)
        assertEquals("5 ACK", ack.cseq)
    }

    @Test fun digestMatchesPublishedRfc2617ExampleAndCountsNonceUses() {
        val params = SipAuth.AuthParams("testrealm@host.com", "dcd98b7102dd2f0e8b11d0f600bfb0c093",
            "5ccc069c403ebaf9f0171e9517f40e41", "auth", cnonce = "0a4f113b")
        val header = SipAuth.buildAuthHeader("GET", "/dir/index.html", "Mufasa", "Circle Of Life", params)
        assertTrue(header.contains("response=\"6629fae49393a05397450978507c4ef1\""))
        assertTrue(header.contains("nc=00000001"))
        assertTrue(SipAuth.buildAuthHeader("GET", "/dir/index.html", "Mufasa", "Circle Of Life", params)
            .contains("nc=00000002"))
    }

    @Test fun proxyChallengeSelectsSupportedAlgorithmAndQop() {
        val challenge = SipMessage.parse("SIP/2.0 407 Proxy Authentication Required\r\n" +
            "Proxy-Authenticate: Digest realm=\"example.org\", nonce=\"one\", algorithm=SHA-256, qop=\"auth,auth-int\"\r\n" +
            "Proxy-Authenticate: Digest realm=\"example.org\", nonce=\"two\", algorithm=MD5, qop=\"auth\"\r\n\r\n")!!
        val params = SipAuth.parseChallenge(challenge)!!
        assertEquals("SHA-256", params.algorithm)
        assertEquals("auth", params.qop)
        assertTrue(SipAuth.buildInviteAuthHeader("sip:simp@example.org", "1000", "secret", params)
            .startsWith("Proxy-Authorization: Digest "))
    }

    @Test fun registrationAndCellularCallerUseAuthenticatedSipIdentity() {
        val register = SipMessage.parse(SipBuilder.register("simp", "example.org", 5061,
            "192.168.1.2", 12345, "reg", 1))!!
        assertTrue(register.from!!.contains("simp@example.org"))
        val outbound = SipMessage.parse(SipBuilder.invite("sip:1000@example.org", "simp", "example.org",
            "192.168.1.2", 12345, "call", 1, 4000, callerIdNumber = "+48123456789"))!!
        assertTrue(outbound.from!!.contains("sip:simp@example.org"))
        assertEquals("+48123456789", outbound.callerNumber)
    }

    @Test fun tlsSipTransportFramesMultiByteUtf8BodiesSplitMidCodepointAndCapsBufferAt64KiB() {
        val body1 = "Cześć 👋 Zażółć gęślą jaźń — こんにちは世界 🌍!"
        val msg1Raw = SipBuilder.message(
            targetUri = "sip:1000@example.org",
            fromUser = "simp",
            domain = "example.org",
            localIp = "192.168.1.2",
            localPort = 5061,
            callId = "utf8-msg-1",
            cseq = 1,
            body = body1,
        )
        val body2 = "Druga wiadomość 🚀 café naïve"
        val msg2Raw = SipBuilder.message(
            targetUri = "sip:1000@example.org",
            fromUser = "simp",
            domain = "example.org",
            localIp = "192.168.1.2",
            localPort = 5061,
            callId = "utf8-msg-2",
            cseq = 2,
            body = body2,
        )
        // Prepend and interleave RFC 5626 bare CRLF keepalives, then stream 3 bytes at a time
        // so 2-byte, 3-byte, and 4-byte UTF-8 sequences are sliced right across read() boundaries!
        val wireBytes = ("\r\n\r\n" + msg1Raw + "\r\n" + msg2Raw).toByteArray(Charsets.UTF_8)
        for (chunkSize in listOf(1, 3, 7, 64)) {
            var pos = 0
            val dripStream = object : java.io.InputStream() {
                override fun read(): Int = if (pos >= wireBytes.size) -1 else (wireBytes[pos++].toInt() and 0xff)
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos >= wireBytes.size) return -1
                    val n = minOf(len, chunkSize, wireBytes.size - pos)
                    System.arraycopy(wireBytes, pos, b, off, n)
                    pos += n
                    return n
                }
            }
            val transport = TlsSipTransport("pbx.example.org", 5061, dripStream)
            val first = SipMessage.parse(transport.receive()!!.first)!!
            val second = SipMessage.parse(transport.receive()!!.first)!!
            assertEquals("Failed for chunkSize=$chunkSize", body1, first.body)
            assertEquals("Failed for chunkSize=$chunkSize", body2, second.body)
            assertEquals(body1.toByteArray(Charsets.UTF_8).size.toString(), first.header("content-length"))
            assertEquals(body2.toByteArray(Charsets.UTF_8).size.toString(), second.header("content-length"))
        }

        // Verify invite and ok200 also emit UTF-8 byte Content-Length.
        val utf8Host = "host-żółć.example.org"
        val inviteRaw = SipBuilder.invite("sip:100@example.org", "simp", "example.org", utf8Host, 5061, "c-utf8", 1, 4000)
        val parsedInvite = SipMessage.parse(inviteRaw)!!
        assertEquals(parsedInvite.body.toByteArray(Charsets.UTF_8).size.toString(), parsedInvite.header("content-length"))
        val okRaw = SipBuilder.ok200(parsedInvite, "simp", utf8Host, 5061, localRtpPort = 4002)
        val parsedOk = SipMessage.parse(okRaw)!!
        assertEquals(parsedOk.body.toByteArray(Charsets.UTF_8).size.toString(), parsedOk.header("content-length"))

        // Unbounded header flood > 65_536 bytes without \r\n\r\n MUST throw IOException.
        val floodBytes = ByteArray(TlsSipTransport.MAX_BUFFER_BYTES + 128) { 'A'.code.toByte() }
        val floodTransport = TlsSipTransport("pbx.example.org", 5061, java.io.ByteArrayInputStream(floodBytes))
        try {
            floodTransport.receive()
            fail("Expected IOException when TLS SIP frame exceeds 64 KiB cap")
        } catch (_: java.io.IOException) {
        }

        // Oversized Content-Length (> 64 KiB or > Int.MAX_VALUE) MUST throw IOException immediately without smuggling.
        val oversizedCl = ("MESSAGE sip:1@example.org SIP/2.0\r\nContent-Length: 999999999999\r\n\r\nsmuggled")
            .toByteArray(Charsets.UTF_8)
        val clTransport = TlsSipTransport("pbx.example.org", 5061, java.io.ByteArrayInputStream(oversizedCl))
        try {
            clTransport.receive()
            fail("Expected IOException on oversized Content-Length")
        } catch (_: java.io.IOException) {
        }
    }
}
