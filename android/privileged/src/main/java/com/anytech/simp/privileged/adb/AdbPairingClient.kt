package com.anytech.simp.privileged.adb

import android.net.ssl.SSLSockets
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import javax.net.ssl.SSLSocket

/**
 * Android 11+ (`API 30+`) Wireless-ADB pairing client using public
 * `android.net.ssl.SSLSockets.exportKeyingMaterial` and pure-JVM [AdbPairingCrypto].
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class AdbPairingClient(
    private val host: String,
    private val port: Int,
    private val pairCode: String,
    private val key: AdbKey,
    private val timeoutMs: Int = 10_000,
) : Closeable {
    private var rawSocket: Socket? = null
    private var sslSocket: SSLSocket? = null
    private var inputStream: DataInputStream? = null
    private var outputStream: DataOutputStream? = null

    fun start(): Boolean {
        val tcp = Socket()
        rawSocket = tcp
        try {
            tcp.connect(InetSocketAddress(host, port), timeoutMs)
            tcp.soTimeout = timeoutMs
            tcp.tcpNoDelay = true

            val tls = key.sslContext.socketFactory.createSocket(tcp, host, port, true) as SSLSocket
            sslSocket = tls
            tls.soTimeout = timeoutMs
            tls.startHandshake()

            val exportedKey = exportTlsKeyingMaterial(tls)
                ?: throw IOException("TLS keying material export returned null")
            if (exportedKey.size != AdbPairingCrypto.EXPORTED_KEY_SIZE) {
                throw IOException("Unexpected exported keying material length: ${exportedKey.size}")
            }

            val codeBytes = pairCode.trim().toByteArray(StandardCharsets.UTF_8)
            val passwordMaterial = ByteArray(codeBytes.size + exportedKey.size)
            codeBytes.copyInto(passwordMaterial, 0)
            exportedKey.copyInto(passwordMaterial, codeBytes.size)

            val dataIn = DataInputStream(tls.inputStream)
            val dataOut = DataOutputStream(tls.outputStream)
            inputStream = dataIn
            outputStream = dataOut

            AdbPairingCrypto.exchangeOverStreams(
                input = dataIn,
                output = dataOut,
                passwordMaterial = passwordMaterial,
                adbPublicKeyPayload = key.adbPublicKey,
                isClient = true,
            )
            return true
        } finally {
            close()
        }
    }

    override fun close() {
        try {
            inputStream?.close()
        } catch (_: Throwable) {
        }
        try {
            outputStream?.close()
        } catch (_: Throwable) {
        }
        try {
            sslSocket?.close()
        } catch (_: Throwable) {
        }
        try {
            rawSocket?.close()
        } catch (_: Throwable) {
        }
        inputStream = null
        outputStream = null
        sslSocket = null
        rawSocket = null
    }

    private fun exportTlsKeyingMaterial(tls: SSLSocket): ByteArray? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return SSLSockets.exportKeyingMaterial(
                tls,
                AdbPairingCrypto.EXPORTED_KEY_LABEL,
                null,
                AdbPairingCrypto.EXPORTED_KEY_SIZE,
            )
        }
        // Android 11 (API 30) predates public SSLSockets.exportKeyingMaterial (added in API 31).
        @Suppress("PrivateApi")
        val conscrypt = Class.forName("com.android.org.conscrypt.Conscrypt")
        val export = conscrypt.getMethod(
            "exportKeyingMaterial",
            SSLSocket::class.java,
            String::class.java,
            ByteArray::class.java,
            Int::class.javaPrimitiveType,
        )
        return export.invoke(
            null,
            tls,
            AdbPairingCrypto.EXPORTED_KEY_LABEL,
            null,
            AdbPairingCrypto.EXPORTED_KEY_SIZE,
        ) as? ByteArray
    }
}
