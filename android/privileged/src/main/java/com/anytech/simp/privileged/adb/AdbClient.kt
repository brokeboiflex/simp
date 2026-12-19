package com.anytech.simp.privileged.adb

import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLSocket

/**
 * Local Wireless-ADB client supporting `A_CNXN`, `A_STLS` (TLS 1.3), and legacy `A_AUTH`,
 * with bounded timeouts and deterministic socket cleanup.
 */
internal class AdbClient(
    private val host: String,
    private val port: Int,
    private val key: AdbKey,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 15_000,
    private val allowTlsBelowApi29ForTest: Boolean = false,
) : Closeable {
    private var socket: Socket? = null
    private var plainInputStream: DataInputStream? = null
    private var plainOutputStream: DataOutputStream? = null

    private var useTls = false
    private var tlsSocket: SSLSocket? = null
    private var tlsInputStream: DataInputStream? = null
    private var tlsOutputStream: DataOutputStream? = null

    private val activeInput: DataInputStream
        get() = checkNotNull(if (useTls) tlsInputStream else plainInputStream) { "AdbClient is not connected" }

    private val activeOutput: DataOutputStream
        get() = checkNotNull(if (useTls) tlsOutputStream else plainOutputStream) { "AdbClient is not connected" }

    fun connect() {
        val raw = Socket()
        this.socket = raw
        try {
            raw.connect(InetSocketAddress(host, port), connectTimeoutMs)
            raw.soTimeout = readTimeoutMs
            raw.tcpNoDelay = true
            plainInputStream = DataInputStream(raw.getInputStream())
            plainOutputStream = DataOutputStream(raw.getOutputStream())

            write(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, "host::")

            var message = read()
            if (message.command == AdbProtocol.A_STLS) {
                if (!allowTlsBelowApi29ForTest && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    throw IOException("ADB over TLS requires Android 10 (API 29) or newer")
                }
                write(AdbProtocol.A_STLS, AdbProtocol.A_STLS_VERSION, 0, null as ByteArray?)

                val ssl = key.sslContext.socketFactory.createSocket(raw, host, port, true) as SSLSocket
                this.tlsSocket = ssl
                ssl.soTimeout = readTimeoutMs
                ssl.startHandshake()

                tlsInputStream = DataInputStream(ssl.inputStream)
                tlsOutputStream = DataOutputStream(ssl.outputStream)
                useTls = true

                message = read()
            } else if (message.command == AdbProtocol.A_AUTH) {
                if (message.arg0 != AdbProtocol.ADB_AUTH_TOKEN) {
                    throw IOException("Expected A_AUTH ADB_AUTH_TOKEN, got arg0=${message.arg0}")
                }
                write(AdbProtocol.A_AUTH, AdbProtocol.ADB_AUTH_SIGNATURE, 0, key.sign(message.data))

                message = read()
                if (message.command != AdbProtocol.A_CNXN) {
                    write(AdbProtocol.A_AUTH, AdbProtocol.ADB_AUTH_RSAPUBLICKEY, 0, key.adbPublicKey)
                    message = read()
                }
            }

            if (message.command != AdbProtocol.A_CNXN) {
                throw IOException("ADB handshake failed: expected A_CNXN, got ${message.toStringShort()}")
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    fun command(serviceSpec: String, listener: ((ByteArray) -> Unit)? = null) {
        val localId = 1
        write(AdbProtocol.A_OPEN, localId, 0, serviceSpec)

        var message = read()
        when (message.command) {
            AdbProtocol.A_OKAY -> {
                while (true) {
                    message = read()
                    val remoteId = message.arg0
                    when (message.command) {
                        AdbProtocol.A_WRTE -> {
                            val chunk = message.data
                            if (message.dataLength > 0 && chunk != null) {
                                listener?.invoke(chunk)
                            }
                            write(AdbProtocol.A_OKAY, localId, remoteId, null as ByteArray?)
                        }
                        AdbProtocol.A_CLSE -> {
                            write(AdbProtocol.A_CLSE, localId, remoteId, null as ByteArray?)
                            break
                        }
                        else -> throw IOException("Expected A_WRTE or A_CLSE, got ${message.toStringShort()}")
                    }
                }
            }
            AdbProtocol.A_CLSE -> {
                val remoteId = message.arg0
                write(AdbProtocol.A_CLSE, localId, remoteId, null as ByteArray?)
                throw IOException("ADB service '$serviceSpec' closed immediately by adbd")
            }
            else -> throw IOException("Expected A_OKAY or A_CLSE, got ${message.toStringShort()}")
        }
    }

    fun runShellCommand(shellCmd: String, maxOutputBytes: Int = 65_536): String {
        val out = ByteArrayOutputStream()
        command("shell:$shellCmd") { chunk ->
            val remaining = maxOutputBytes - out.size()
            if (remaining > 0) {
                out.write(chunk, 0, minOf(chunk.size, remaining))
            }
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun write(command: Int, arg0: Int, arg1: Int, data: ByteArray?) {
        write(AdbMessage(command, arg0, arg1, data))
    }

    private fun write(command: Int, arg0: Int, arg1: Int, text: String) {
        write(AdbMessage(command, arg0, arg1, text))
    }

    private fun write(message: AdbMessage) {
        val out = activeOutput
        out.write(message.toByteArray())
        out.flush()
    }

    private fun read(): AdbMessage {
        val input = activeInput
        val headerBuf = ByteBuffer.allocate(AdbMessage.HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN)
        input.readFully(headerBuf.array(), 0, AdbMessage.HEADER_LENGTH)

        val command = headerBuf.int
        val arg0 = headerBuf.int
        val arg1 = headerBuf.int
        val dataLength = headerBuf.int
        val checksum = headerBuf.int
        val magic = headerBuf.int

        if (dataLength < 0 || dataLength > AdbProtocol.MAX_ACCEPTABLE_PAYLOAD) {
            throw IOException("Invalid ADB message payload length: $dataLength")
        }
        val payload = if (dataLength > 0) {
            ByteArray(dataLength).also { input.readFully(it, 0, dataLength) }
        } else {
            null
        }

        val msg = AdbMessage(
            command = command,
            arg0 = arg0,
            arg1 = arg1,
            dataLength = dataLength,
            dataChecksum = checksum,
            magic = magic,
            data = payload,
        )
        msg.validateOrThrow()
        return msg
    }

    override fun close() {
        useTls = false
        try {
            tlsInputStream?.close()
        } catch (_: Throwable) {
        }
        try {
            tlsOutputStream?.close()
        } catch (_: Throwable) {
        }
        try {
            tlsSocket?.close()
        } catch (_: Throwable) {
        }
        try {
            plainInputStream?.close()
        } catch (_: Throwable) {
        }
        try {
            plainOutputStream?.close()
        } catch (_: Throwable) {
        }
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        tlsInputStream = null
        tlsOutputStream = null
        tlsSocket = null
        plainInputStream = null
        plainOutputStream = null
        socket = null
    }
}
