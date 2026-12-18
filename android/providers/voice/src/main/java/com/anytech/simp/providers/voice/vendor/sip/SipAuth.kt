// MIT, Copyright (c) 2026 pulpoff. See ../LICENSE.gsm2sip
package com.anytech.simp.providers.voice.vendor.sip

import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** RFC 3261 digest authentication, including proxy challenges and qop=auth. */
object SipAuth {
    private val parameter = Regex("""([\w-]+)\s*=\s*(?:"((?:\\.|[^"])*)"|([^,\s]+))""")

    fun parseChallenge(msg: SipMessage): AuthParams? {
        val proxy = msg.statusCode == 407
        val name = if (proxy) "proxy-authenticate" else "www-authenticate"
        for (header in msg.headerValues(name)) {
            if (!header.startsWith("Digest ", ignoreCase = true)) continue
            val values = parameter.findAll(header.substring(7)).associate {
                it.groupValues[1].lowercase() to (it.groups[2]?.value ?: it.groupValues[3])
            }
            val algorithm = (values["algorithm"] ?: "MD5").uppercase()
            if (algorithm !in setOf("MD5", "SHA-256")) continue
            val qops = values["qop"]?.split(',')?.map { it.trim().lowercase() }
            if (qops != null && "auth" !in qops) continue
            return AuthParams(
                values["realm"] ?: continue, values["nonce"] ?: continue,
                values["opaque"], if (qops == null) null else "auth", algorithm, proxy
            )
        }
        return null
    }

    fun buildAuthHeader(
        method: String, uri: String, username: String, password: String, params: AuthParams
    ): String {
        fun hash(value: String) = MessageDigest.getInstance(params.algorithm)
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val ha1 = hash("$username:${params.realm}:$password")
        val ha2 = hash("$method:$uri")
        val nc = "%08x".format(params.nonceCount.incrementAndGet())
        val response = if (params.qop == "auth") {
            hash("$ha1:${params.nonce}:$nc:${params.cnonce}:auth:$ha2")
        } else {
            hash("$ha1:${params.nonce}:$ha2")
        }
        fun quoted(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append(if (params.proxy) "Proxy-Authorization: Digest " else "Authorization: Digest ")
            append("username=\"${quoted(username)}\", realm=\"${quoted(params.realm)}\", ")
            append("nonce=\"${quoted(params.nonce)}\", uri=\"${quoted(uri)}\", ")
            append("response=\"$response\", algorithm=${params.algorithm}")
            if (params.qop != null) append(", qop=auth, nc=$nc, cnonce=\"${params.cnonce}\"")
            params.opaque?.let { append(", opaque=\"${quoted(it)}\"") }
            append("\r\n")
        }
    }

    fun buildInviteAuthHeader(uri: String, username: String, password: String, params: AuthParams): String =
        buildAuthHeader("INVITE", uri, username, password, params)

    data class AuthParams(
        val realm: String,
        val nonce: String,
        val opaque: String?,
        val qop: String?,
        val algorithm: String = "MD5",
        val proxy: Boolean = false,
        val cnonce: String = UUID.randomUUID().toString().replace("-", ""),
        val nonceCount: AtomicInteger = AtomicInteger(0)
    )
}
