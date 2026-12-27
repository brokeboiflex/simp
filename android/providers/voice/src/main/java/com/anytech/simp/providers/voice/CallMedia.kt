package com.anytech.simp.providers.voice

import android.os.ParcelFileDescriptor
import com.anytech.simp.privileged.IAudioBroker
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.providers.voice.vendor.rtp.*
import com.anytech.simp.providers.voice.vendor.sip.SipCall
import java.io.*
import java.net.*
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.*
import okio.ByteString.Companion.toByteString

/** Bounded real-time media. No microphone recording, files or unbounded audio queues. */
internal class CallMedia(private val broker: IAudioBroker, private val failed: (String) -> Unit) {
    companion object {
        internal const val INITIAL_CONSUMER_ATTACH_TIMEOUT_NS = 10_000_000_000L
        internal const val REMOTE_AUDIO_IDLE_TIMEOUT_NS = 30_000_000_000L
        private const val WS_CLOSE_FLUSH_TIMEOUT_MS = 500L

        internal fun checkRawOrRemoteTimeout(
            attached: Boolean,
            rawMode: Boolean,
            receivedFrames: Int,
            attachedAtNs: Long,
            lastAudioNs: Long,
            nowNs: Long,
        ): String? {
            if (!attached) return null
            if (rawMode && receivedFrames == 0 && nowNs - attachedAtNs > INITIAL_CONSUMER_ATTACH_TIMEOUT_NS) {
                return "No audio consumer attached within 10 seconds"
            }
            if (nowNs - lastAudioNs > REMOTE_AUDIO_IDLE_TIMEOUT_NS) {
                return "No remote audio for 30 seconds"
            }
            return null
        }

        internal fun closeWebSocketGracefully(
            socket: WebSocket?,
            cancelDelayMs: Long = WS_CLOSE_FLUSH_TIMEOUT_MS,
        ) {
            if (socket == null) return
            val closing = try {
                socket.close(1000, "Call ended")
            } catch (_: Exception) {
                false
            }
            if (!closing || cancelDelayMs <= 0L) {
                try {
                    socket.cancel()
                } catch (_: Exception) {
                }
                return
            }
            Thread({
                try {
                    Thread.sleep(cancelDelayMs)
                } catch (_: InterruptedException) {
                }
                try {
                    socket.cancel()
                } catch (_: Exception) {
                }
            }, "SIMP-audio-ws-close").apply {
                isDaemon = true
                start()
            }
        }
    }

    private val running = AtomicBoolean(false)
    private var pipe: ParcelFileDescriptor? = null
    private var network: DatagramSocket? = null
    private var ws: WebSocket? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private val playback = ArrayBlockingQueue<ByteArray>(8)
    private val receivedFrames = AtomicInteger()
    private val droppedFrames = AtomicInteger()
    private val silenceFrames = AtomicInteger()
    private val workers = mutableListOf<Thread>()
    private val attached = AtomicBoolean(false)
    private var audioRate = 0
    @Volatile private var rawMode = false
    @Volatile private var attachedAt = 0L
    @Volatile private var captureConsumer: ((ByteArray) -> Unit)? = null
    @Volatile private var lastAudio = System.nanoTime()
    @Volatile private var playoutReadyAt = Long.MAX_VALUE
    private fun beginMedia() {
        val now = System.nanoTime()
        attachedAt = now
        lastAudio = now
        playoutReadyAt = now + 60_000_000L
        attached.set(true)
    }
    private fun openAudio(rate: Int): ParcelFileDescriptor {
        // Telecom can report ACTIVE before the vendor switches its audio mode.
        for (attempt in 0..2) {
            try { return broker.startAudio(rate) }
            catch (e: Exception) { if (attempt == 2) throw e; Thread.sleep(150L * (attempt + 1)) }
        }
        error("Call audio startup failed")
    }
    fun prepareSipAudio() {
        if (pipe != null) return
        // Open before SIP answers, without knowing which codec the peer will
        // choose. Preserve compatibility with images that only accept 8 kHz.
        var rate = 16000
        val endpoint = try { openAudio(rate) } catch (widebandFailure: Exception) {
            rate = 8000
            try { openAudio(rate) } catch (e: Exception) { e.addSuppressed(widebandFailure); throw e }
        }
        startAudio(rate, endpoint)
        android.util.Log.i("SIMP-Media", "Phone audio prepared at $rate Hz before SIP media attachment")
    }
    private fun startAudio(rate: Int, endpoint: ParcelFileDescriptor = openAudio(rate)) {
        check(pipe == null) { "Call audio is already prepared" }
        pipe = endpoint; audioRate = rate
        input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(pipe!!.fileDescriptor)))
        output = ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(pipe!!.fileDescriptor))
        running.set(true)
        lastAudio = System.nanoTime()
        worker("playback") {
            val silence = ByteArray(rate / 50 * 2)
            val clock = PcmPlayoutClock(rate, System.nanoTime())
            while (running.get()) {
                // This is a buffered socket, not AudioTrack. Waiting for each
                // packet here can insert silence and then burst the late audio.
                var wait = clock.nanosUntil(System.nanoTime())
                while (wait > 0 && running.get()) {
                    TimeUnit.NANOSECONDS.sleep(wait)
                    wait = clock.nanosUntil(System.nanoTime())
                }
                if (!running.get()) break
                // Preparation can precede SIP by seconds. Give newly attached
                // media its own jitter prefill while the device keeps running.
                val pcm = if (System.nanoTime() < playoutReadyAt) silence
                    else playback.poll() ?: silence.also { silenceFrames.incrementAndGet() }
                output!!.write(pcm)
                val now = System.nanoTime()
                clock.advance(pcm.size, now)
                checkRawOrRemoteTimeout(
                    attached = attached.get(),
                    rawMode = rawMode,
                    receivedFrames = receivedFrames.get(),
                    attachedAtNs = attachedAt,
                    lastAudioNs = lastAudio,
                    nowNs = now,
                )?.let { error(it) }
            }
        }
        worker("capture") {
            val frame = ByteArray(rate / 50 * 2)
            while (running.get()) {
                input!!.readFully(frame)
                // Drain during SIP setup so connecting never releases stale
                // cellular audio that accumulated in the broker's socket.
                if (running.get()) captureConsumer?.invoke(frame)
            }
        }
    }
    private fun worker(name: String, block: () -> Unit) {
        val thread = Thread({
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO); block() }
            catch (e: Exception) { if (running.get()) failed(e.message ?: "Media stopped") }
        }, "SIMP-$name")
        workers.add(thread); thread.start()
    }
    private fun enqueue(pcm: ByteArray) {
        lastAudio = System.nanoTime()
        receivedFrames.incrementAndGet()
        if (!playback.offer(pcm)) { playback.poll(); droppedFrames.incrementAndGet(); playback.offer(pcm) }
    }
    fun startRaw(host: GatewayRuntime, callId: String) {
        // Open the phone audio the way SIP does and convert the 8 kHz wire
        // frames: a vendor TX route accepted 8 kHz playback on an incoming call
        // without injecting it, while the same route at 16 kHz carried SIP audio.
        rawMode = true
        prepareSipAudio()
        val toHardware = PcmRateConverter(8000, audioRate)
        val toWire = PcmRateConverter(audioRate, 8000)
        val request = Request.Builder().url(host.endpoint("devices/${host.deviceId()}/audio/$callId")).header("x-api-key", host.apiKey()).build()
        ws = host.http().newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                if (bytes.size != 320) { failed("Invalid PCM frame size"); return }
                enqueue(toHardware.convert(bytes.toByteArray()))
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, reason); if (running.get()) failed("Audio peer disconnected") }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { if (running.get()) failed("Audio peer disconnected") }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { if (running.get()) failed("Audio connection failed") }
        })
        captureConsumer = { frame -> ws?.let { if (it.queueSize() < 64000) it.send(toWire.convert(frame).toByteString()) }; Unit }
        beginMedia()
        android.util.Log.i("SIMP-Media", "Raw media attached: wire=8000 Hz, phone=$audioRate Hz")
    }
    fun startSip(call: SipCall, socket: DatagramSocket, dtmf: (Char, Int) -> Unit) {
        require(call.srtpActive) { "PBX must negotiate SRTP" }
        require(call.negotiatedPayloadType in listOf(0, 8, 9)) { "PBX offered no supported voice codec" }
        val addr = InetAddress.getByName(requireNotNull(call.remoteRtpAddress))
        require(call.remoteRtpPort in 1..65535) { "PBX supplied no RTP port" }
        network = socket; socket.soTimeout = 1000
        val rate = if (call.negotiatedPayloadType == 9) 16000 else 8000
        val send = SrtpContext(requireNotNull(call.localSrtpKeys))
        val recv = SrtpContext(requireNotNull(call.remoteSrtpKeys))
        val encoder = G722Codec(); val decoder = G722Codec()
        val detector = DtmfDetector({}, { digit, duration -> dtmf(digit, duration) })
        val remotePort = AtomicInteger(call.remoteRtpPort)
        prepareSipAudio()
        val toHardware = PcmRateConverter(rate, audioRate)
        val toCodec = PcmRateConverter(audioRate, rate)
        beginMedia()
        worker("rtp-receive") {
            val buf = ByteArray(2048)
            var lastSeq = -1
            while (running.get()) {
                val packet = DatagramPacket(buf, buf.size)
                try { socket.receive(packet) } catch (_: SocketTimeoutException) { continue }
                // Only the negotiated host is eligible for symmetric RTP; authenticate before latching.
                if (packet.address != addr) continue
                val plain = recv.unprotect(packet.data, packet.length) ?: continue
                val rtp = RtpPacket.decode(plain) ?: continue
                remotePort.set(packet.port)
                if (rtp.payloadType == call.telephoneEventPt) { detector.onPacket(rtp.timestamp, rtp.payload); continue }
                if (rtp.payloadType != call.negotiatedPayloadType) continue
                if (lastSeq >= 0 && ((rtp.sequenceNumber - lastSeq) and 65535) > 32767) continue
                lastSeq = rtp.sequenceNumber
                val pcm = when (rtp.payloadType) { 9 -> decoder.decodeToBytes(rtp.payload); 8 -> PcmaCodec.decode8k(rtp.payload); else -> Pcmu.decode(rtp.payload) }
                if (pcm.isNotEmpty() && pcm.size <= rate / 5 * 2) enqueue(toHardware.convert(pcm))
            }
        }
        val random = SecureRandom(); var sequence = random.nextInt(65536); var timestamp = random.nextInt().toLong() and 0xffffffffL
        val ssrc = random.nextInt().toLong() and 0xffffffffL
        captureConsumer = { frame ->
            val pcm = toCodec.convert(frame)
            val encoded = when (call.negotiatedPayloadType) { 9 -> encoder.encode(pcm); 8 -> PcmaCodec.encode8k(pcm); else -> Pcmu.encode(pcm) }
            val plain = RtpPacket(call.negotiatedPayloadType, sequence, timestamp, ssrc, encoded).encode()
            val protected = send.protect(plain) ?: error("SRTP encryption failed")
            socket.send(DatagramPacket(protected, protected.size, addr, remotePort.get()))
            sequence = (sequence + 1) and 65535; timestamp = (timestamp + 160) and 0xffffffffL
        }
        android.util.Log.i("SIMP-Media", "SIP media attached: codec=$rate Hz, phone=$audioRate Hz")
    }
    fun close() {
        running.set(false); captureConsumer = null; attached.set(false)
        val socket = ws; ws = null
        closeWebSocketGracefully(socket)
        network?.close()
        try { pipe?.let { android.system.Os.shutdown(it.fileDescriptor, android.system.OsConstants.SHUT_RDWR) } } catch (_: Exception) {}
        try { input?.close() } catch (_: Exception) {}
        try { output?.close() } catch (_: Exception) {}
        try { pipe?.close() } catch (_: Exception) {}
        try { broker.stopAudio() } catch (_: Exception) {}
        workers.forEach { it.interrupt() }; playback.clear()
        android.util.Log.i("SIMP-Media", "Playback packets=${receivedFrames.get()}, dropped=${droppedFrames.get()}, silenceFrames=${silenceFrames.get()}")
    }
}

/** G.711 mu-law: 14-bit magnitude, 132 bias, 8 logarithmic segments. */
internal object Pcmu {
    fun encode(pcm: ByteArray): ByteArray = ByteArray(pcm.size / 2) { i ->
        var sample = (((pcm[i * 2 + 1].toInt()) shl 8) or (pcm[i * 2].toInt() and 255))
        val sign = if (sample < 0) 128 else 0
        if (sample < 0) sample = -sample
        sample = minOf(sample, 32635) + 132
        var exponent = 7; var mask = 16384
        while (exponent > 0 && sample and mask == 0) { exponent--; mask = mask shr 1 }
        (sign or (exponent shl 4) or ((sample shr (exponent + 3)) and 15)).inv().toByte()
    }
    fun decode(data: ByteArray): ByteArray {
        val out = ByteArray(data.size * 2)
        data.forEachIndexed { i, byte ->
            val value = byte.toInt().inv() and 255
            val magnitude = (((value and 15) shl 3) + 132) shl ((value shr 4) and 7)
            val sample = if (value and 128 != 0) 132 - magnitude else magnitude - 132
            out[i * 2] = sample.toByte(); out[i * 2 + 1] = (sample shr 8).toByte()
        }
        return out
    }
}
