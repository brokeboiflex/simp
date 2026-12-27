// MIT, Copyright (c) 2026 pulpoff. See ../LICENSE.gsm2sip
package com.anytech.simp.providers.voice.vendor.sip

import android.net.Network
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * How SIP messages get on and off the wire.
 *
 * The two transports differ in more than encryption.  UDP is connectionless
 * and message-oriented: one datagram is exactly one SIP message, and the peer
 * address arrives with it.  TLS is a single long-lived byte stream to one
 * server, where message boundaries exist only because the headers say how long
 * the body is.  Everything above this interface is written once against the
 * datagram model, so the stream transport is responsible for handing back
 * whole messages and nothing else.
 */
interface SipTransport {

    /** Local port in Via and Contact.  Fixed for UDP, ephemeral for TLS. */
    val localPort: Int

    /** Token for the Via header: `SIP/2.0/<this>`. */
    val viaTransport: String

    /** True once usable.  A dropped TLS connection turns this false. */
    val isOpen: Boolean

    /** Bind (UDP) or connect and handshake (TLS).  Throws on failure. */
    fun open()

    /**
     * Send one message.  [host] and [port] are honoured by UDP; TLS has a
     * single peer and writes to its connection regardless.
     */
    fun send(data: String, host: String, port: Int)

    /**
     * One complete SIP message and the peer it came from, or null when the
     * read timed out with nothing to report.  Blocks up to the socket timeout.
     */
    fun receive(): Pair<String, Pair<String, Int>>?

    fun close()
}

/** The original datagram transport: one packet in, one message out. */
class UdpSipTransport(
    override val localPort: Int,
    private val network: Network? = null,
    private val soTimeoutMs: Int = 5000
) : SipTransport {

    override val viaTransport = "UDP"

    private var fd: java.io.FileDescriptor? = null
    private val buf = ByteArray(4096)

    override val isOpen: Boolean get() = fd?.valid() == true

    override fun open() {
        close()
        val f = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_UDP)
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                Os.setsockoptInt(f, OsConstants.SOL_SOCKET, OsConstants.SO_REUSEADDR, 1)
            }
            // setsockoptTimeval is API 29; below it the timeout is a poll()
            // in receive() instead, or opening a UDP transport crashed with
            // NoSuchMethodError on Android 9.
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                Os.setsockoptTimeval(f, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO,
                    StructTimeval.fromMillis(soTimeoutMs.toLong()))
            }
            network?.bindSocket(f)
            Os.bind(f, InetAddress.getByName("0.0.0.0"), localPort)
            fd = f
        } catch (e: Exception) {
            try { Os.close(f) } catch (_: Exception) { }
            throw e
        }
    }

    override fun send(data: String, host: String, port: Int) {
        val bytes = data.toByteArray(Charsets.UTF_8)
        fd?.let { Os.sendto(it, bytes, 0, bytes.size, 0, InetAddress.getByName(host), port) }
    }

    /** Pre-resolved server address, so sending never blocks on DNS. */
    fun send(data: String, addr: InetAddress, port: Int) {
        val bytes = data.toByteArray(Charsets.UTF_8)
        fd?.let { Os.sendto(it, bytes, 0, bytes.size, 0, addr, port) }
    }

    override fun receive(): Pair<String, Pair<String, Int>>? {
        val f = fd ?: return null
        return try {
            if (android.os.Build.VERSION.SDK_INT < 29) {
                val pfd = android.system.StructPollfd().apply {
                    fd = f; events = OsConstants.POLLIN.toShort()
                }
                if (Os.poll(arrayOf(pfd), soTimeoutMs) <= 0) return null
            }
            val source = InetSocketAddress(0)
            val length = Os.recvfrom(f, buf, 0, buf.size, 0, source)
            val data = String(buf, 0, length, Charsets.UTF_8)
            data to (source.address.hostAddress.orEmpty() to source.port)
        } catch (_: android.system.ErrnoException) {
            null
        } catch (_: SocketException) {
            null
        }
    }

    override fun close() {
        fd?.let { try { Os.close(it) } catch (_: Exception) { } }
        fd = null
    }
}

/**
 * SIP over TLS (RFC 3261 §18), signalling only -- RTP is untouched and still
 * travels in the clear.
 *
 * One connection carries everything in both directions, including requests the
 * server originates: an inbound INVITE arrives on the same socket this opened,
 * which is why nothing here listens for connections and why Contact does not
 * have to be reachable from outside.  That also makes the NAT problem go away
 * -- a TCP mapping is held open by the connection itself, so the 25s datagram
 * heartbeat is unnecessary here.
 *
 * Certificates are checked against the system trust store, and the hostname
 * against the certificate, before the handshake is allowed to finish.  There
 * is deliberately no option to skip either: a SIP registration carries the
 * account password, and an unverified TLS connection would hand it to whoever
 * answered.
 */
class TlsSipTransport(
    private val host: String,
    private val port: Int,
    private val network: Network? = null,
    private val soTimeoutMs: Int = 5000,
    private val log: (String) -> Unit = {}
) : SipTransport {

    internal constructor(
        host: String,
        port: Int,
        inputForTest: InputStream,
    ) : this(host, port, network = null, soTimeoutMs = 5000) {
        this.input = inputForTest
    }

    override val viaTransport = "TLS"

    private var socket: SSLSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private val readBuf = ByteArray(4096)

    /**
     * Raw bytes read from TLS stream but not yet consumed as a complete SIP message.
     * Framed strictly on byte offsets (`\r\n\r\n` + byte-accurate `Content-Length`) so multi-byte
     * UTF-8 bodies split mid-codepoint across socket reads never corrupt or misalign framing,
     * and capped at [MAX_BUFFER_BYTES] (64 KiB) to prevent memory exhaustion.
     */
    private var pending = ByteArray(4096)
    private var pendingLen = 0

    override val isOpen: Boolean
        get() = socket?.let { it.isConnected && !it.isClosed } == true

    override val localPort: Int get() = socket?.localPort ?: 0

    /** Peer, reported with every message so the caller's API is unchanged. */
    private val peer: Pair<String, Int> get() = host to port

    override fun open() {
        close()
        val s = (SSLSocketFactory.getDefault() as SSLSocketFactory)
            .createSocket() as SSLSocket
        try {
            network?.bindSocket(s)
            s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            s.soTimeout = soTimeoutMs
            s.tcpNoDelay = true
            // A bare SSLSocket validates the chain but NOT the hostname -- that
            // check lives in HttpsURLConnection, not in the socket, so without
            // this any certificate signed by any trusted CA would be accepted for
            // any name.  Asking for "HTTPS" endpoint identification puts the
            // SAN/CN check back where it belongs, before the handshake completes.
            s.sslParameters = s.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
                // SNI, set explicitly.  A socket created without a hostname and
                // then connected to an InetSocketAddress may send no server_name
                // at all, and a multi-domain host answers that with whatever
                // certificate it considers default -- which is then rejected for
                // the wrong reason.
                serverNames = listOf(SNIHostName(host))
            }
            try {
                s.startHandshake()
            } catch (e: java.net.SocketTimeoutException) {
                throw java.io.IOException(
                    "TLS handshake timed out to $host:$port — is $port the TLS port? " +
                        "(plaintext SIP is usually 5060, TLS 5061)", e
                )
            }
        } catch (e: Exception) {
            try { s.close() } catch (_: Exception) { }
            throw e
        }
        socket = s
        input = s.inputStream
        output = s.outputStream
        pendingLen = 0
        log("TLS connected to $host:$port (${s.session.protocol}, ${s.session.cipherSuite})")
    }

    override fun send(data: String, host: String, port: Int) {
        val out = output ?: throw IllegalStateException("TLS transport not open")
        synchronized(this) {
            out.write(data.toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    override fun receive(): Pair<String, Pair<String, Int>>? {
        while (true) {
            // Drain any complete message already buffered before reading from the socket again.
            takeMessage()?.let { return it to peer }

            val ins = input ?: return null
            val n = try {
                ins.read(readBuf)
            } catch (_: SocketTimeoutException) {
                return null
            }
            if (n < 0) {
                throw java.io.EOFException("TLS connection closed by server")
            }
            if (n == 0) continue
            appendPending(readBuf, n)
        }
    }

    private fun stripLeadingCrlf() {
        var start = 0
        while (start < pendingLen &&
            (pending[start] == '\r'.code.toByte() || pending[start] == '\n'.code.toByte())
        ) {
            start++
        }
        if (start > 0) {
            val remaining = pendingLen - start
            if (remaining > 0) {
                System.arraycopy(pending, start, pending, 0, remaining)
            }
            pendingLen = remaining
        }
    }

    private fun appendPending(src: ByteArray, len: Int) {
        if (len <= 0) return
        if (pendingLen + len > MAX_BUFFER_BYTES) {
            stripLeadingCrlf()
        }
        if (pendingLen + len > MAX_BUFFER_BYTES) {
            pendingLen = 0
            throw java.io.IOException("SIP TLS frame exceeded $MAX_BUFFER_BYTES-byte buffer limit")
        }
        val needed = pendingLen + len
        if (needed > pending.size) {
            var newCap = pending.size
            while (newCap < needed) {
                newCap = minOf(MAX_BUFFER_BYTES, newCap * 2)
            }
            pending = pending.copyOf(newCap)
        }
        System.arraycopy(src, 0, pending, pendingLen, len)
        pendingLen += len
    }

    private fun findHeaderSeparatorByteIndex(): Int {
        val limit = pendingLen - 4
        var i = 0
        while (i <= limit) {
            if (pending[i] == '\r'.code.toByte() &&
                pending[i + 1] == '\n'.code.toByte() &&
                pending[i + 2] == '\r'.code.toByte() &&
                pending[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
            i++
        }
        return -1
    }

    /**
     * Pull one complete message off [pending] using raw byte framing, or null if incomplete.
     */
    private fun takeMessage(): String? {
        stripLeadingCrlf()
        if (pendingLen == 0) return null

        val headerEnd = findHeaderSeparatorByteIndex()
        if (headerEnd < 0) return null

        val headers = String(pending, 0, headerEnd, Charsets.UTF_8)
        val bodyStart = headerEnd + 4
        val clMatch = CONTENT_LENGTH.find(headers)
        val bodyLen = if (clMatch == null) {
            0
        } else {
            val parsed = clMatch.groupValues[1].trim().toLongOrNull()
            if (parsed == null || parsed < 0L || bodyStart.toLong() + parsed > MAX_BUFFER_BYTES.toLong()) {
                pendingLen = 0
                throw java.io.IOException("Invalid or oversized SIP Content-Length")
            }
            parsed.toInt()
        }

        val total = bodyStart + bodyLen
        if (pendingLen < total) return null

        val msg = String(pending, 0, total, Charsets.UTF_8)
        val remaining = pendingLen - total
        if (remaining > 0) {
            System.arraycopy(pending, total, pending, 0, remaining)
        }
        pendingLen = remaining
        return msg
    }

    override fun close() {
        try { socket?.close() } catch (e: Exception) { Log.d(TAG, "TLS close: ${e.message}") }
        socket = null
        input = null
        output = null
        pendingLen = 0
    }

    internal companion object {
        const val TAG = "TlsSipTransport"
        const val CONNECT_TIMEOUT_MS = 10_000
        const val MAX_BUFFER_BYTES = 65_536

        /** Both spellings are legal; `l` is the compact form (RFC 3261 §7.3.3). */
        val CONTENT_LENGTH = Regex(
            "^(?:Content-Length|l)\\s*:\\s*(\\d+)\\s*$",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
        )
    }
}
