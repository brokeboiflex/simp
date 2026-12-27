package com.anytech.simp.providers.data

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Lightweight `java.net.ServerSocket` HTTP/1.1 stream pipe mock for testing `DataStreamClient`
 * (`PUT` & `GET /devices/{id}/streams/{streamId}`), including fixed-length, chunked, 0-byte,
 * abrupt mid-stream TCP truncation, and mid-stream stall/cancel scenarios.
 */
internal class EmbeddedStreamTestServer(
    private val expectedApiKey: String? = null,
) : Closeable {
    private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "simp-test-http").apply { isDaemon = true }
    }
    @Volatile
    private var running = true

    val port: Int = serverSocket.localPort
    val uploadedStreams = ConcurrentHashMap<String, ByteArray>()
    val downloadableStreams = ConcurrentHashMap<String, ByteArray>()
    val truncatedStreams = ConcurrentHashMap<String, Pair<ByteArray, Int>>()
    val stallingStreams = ConcurrentHashMap<String, CountDownLatch>()
    val stalledStreamStarted = ConcurrentHashMap<String, CountDownLatch>()
    val preGetResponseHooks = ConcurrentHashMap<String, () -> Unit>()
    val prePutReadHooks = ConcurrentHashMap<String, () -> Unit>()

    init {
        pool.execute {
            while (running) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    break
                }
                pool.execute { handleClient(client) }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 10_000
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1]

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] =
                        line.substring(colon + 1).trim()
                }
            }

            if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
                writeAscii(output, "HTTP/1.1 100 Continue\r\n\r\n")
                output.flush()
            }

            if (expectedApiKey != null && headers["x-api-key"] != expectedApiKey) {
                sendJson(output, 401, """{"error":"Unauthorized"}""")
                return
            }

            val streamId = path.substringAfterLast('/')
            when (method) {
                "PUT" -> {
                    prePutReadHooks[streamId]?.invoke()
                    val body = readRequestBody(input, headers)
                    uploadedStreams[streamId] = body
                    sendJson(output, 200, """{"data":{"streamId":"$streamId","bytes":${body.size}}}""")
                }
                "GET" -> {
                    preGetResponseHooks[streamId]?.invoke()
                    handleGet(sock, output, streamId)
                }
                else -> sendJson(output, 405, """{"error":"Method not allowed"}""")
            }
        }
    }

    private fun handleGet(sock: Socket, output: OutputStream, streamId: String) {
        val stall = stallingStreams[streamId]
        if (stall != null) {
            writeAscii(
                output,
                "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: 1000000\r\nConnection: close\r\n\r\n"
            )
            try {
                output.write(ByteArray(8192) { 0x55 })
                output.flush()
                stalledStreamStarted[streamId]?.countDown()
                stall.await(5, TimeUnit.SECONDS)
            } catch (_: Throwable) {
            }
            return
        }

        val trunc = truncatedStreams[streamId]
        if (trunc != null) {
            val (partial, declaredTotal) = trunc
            writeAscii(
                output,
                "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: $declaredTotal\r\nConnection: close\r\n\r\n"
            )
            output.write(partial)
            output.flush()
            // Abruptly close socket with remaining Content-Length unread so OkHttp raises EOFException!
            try {
                sock.setSoLinger(true, 0)
            } catch (_: Throwable) {
            }
            sock.close()
            return
        }

        val payload = downloadableStreams[streamId]
        if (payload == null) {
            sendJson(output, 404, """{"error":"Stream not found"}""")
            return
        }

        writeAscii(
            output,
            "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
        )
        try {
            if (payload.isNotEmpty()) {
                output.write(payload)
            }
            output.flush()
        } catch (_: Throwable) {
            // Client aborted early (e.g. self-package APK check).
        }
    }

    private fun readRequestBody(input: InputStream, headers: Map<String, String>): ByteArray {
        val transferEncoding = headers["transfer-encoding"].orEmpty()
        if (transferEncoding.contains("chunked", ignoreCase = true)) {
            val bos = ByteArrayOutputStream()
            while (true) {
                val sizeLine = readAsciiLine(input) ?: break
                val semi = sizeLine.indexOf(';')
                val hex = (if (semi >= 0) sizeLine.substring(0, semi) else sizeLine).trim()
                if (hex.isEmpty()) continue
                val chunkLen = hex.toInt(16)
                if (chunkLen == 0) {
                    readAsciiLine(input) // trailing CRLF
                    break
                }
                val chunk = readExact(input, chunkLen)
                bos.write(chunk)
                readAsciiLine(input) // CRLF after chunk
            }
            return bos.toByteArray()
        }
        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
        return if (contentLen <= 0) ByteArray(0) else readExact(input, contentLen)
    }

    private fun readExact(input: InputStream, len: Int): ByteArray {
        val out = ByteArray(len)
        var got = 0
        while (got < len) {
            val n = input.read(out, got, len - got)
            if (n < 0) throw java.io.EOFException("Unexpected EOF after $got/$len bytes")
            got += n
        }
        return out
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = ByteArrayOutputStream()
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (sawAny) sb.toString("US-ASCII") else null
            }
            sawAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.write(b)
        }
        return sb.toString("US-ASCII")
    }

    private fun sendJson(output: OutputStream, status: Int, jsonBody: String) {
        val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            401 -> "Unauthorized"
            404 -> "Not Found"
            else -> "Error"
        }
        writeAscii(
            output,
            "HTTP/1.1 $status $reason\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        )
        output.write(bytes)
        output.flush()
    }

    private fun writeAscii(output: OutputStream, text: String) {
        output.write(text.toByteArray(StandardCharsets.US_ASCII))
    }

    override fun close() {
        running = false
        try {
            serverSocket.close()
        } catch (_: Throwable) {
        }
        pool.shutdownNow()
    }
}
