package com.anytech.simp.providers.screen

import java.nio.charset.StandardCharsets

internal object ScreenFraming {
    const val TAG_VIDEO: Byte = 0x01
    const val TAG_CONTROL: Byte = 0x02

    const val DEVICE_NAME_BYTES: Int = 64
    const val CODEC_META_BYTES: Int = 12
    const val STREAM_HEADER_BYTES: Int = DEVICE_NAME_BYTES + CODEC_META_BYTES // 76

    const val CODEC_ID_H264: Int = 0x68323634
    const val CODEC_ID_H265: Int = 0x68323635

    /** Maximum binary WebSocket message size on `/devices/{id}/screen/{sessionId}` (2 MiB). */
    const val MAX_WS_FRAME_BYTES: Int = 2_097_152

    /** Outbound video payload chunk size (64 KiB -> 65,537-byte binary WS frame, well under 2 MiB). */
    const val MAX_VIDEO_CHUNK_BYTES: Int = 65_536

    /** Outbound device-message payload chunk size (32 KiB). */
    const val MAX_DEVICE_MSG_CHUNK_BYTES: Int = 32_768

    /** Outbound WebSocket send buffer hard high-water mark matching gateway (4 MiB). */
    const val HARD_WS_BACKPRESSURE_BYTES: Long = 4_194_304L
    const val MAX_WS_QUEUE_BYTES: Long = HARD_WS_BACKPRESSURE_BYTES

    /** Soft backpressure threshold (1 MiB) above which outbound sends wait up to the bounded stall timeout. */
    const val SOFT_WS_BACKPRESSURE_BYTES: Long = 1_048_576L

    /** Maximum queued inbound consumer -> device control bytes buffered per session (512 KiB). */
    const val MAX_PENDING_CONTROL_BYTES: Int = 524_288

    fun wrapTaggedFrame(
        tag: Byte,
        payload: ByteArray,
        offset: Int = 0,
        length: Int = payload.size - offset,
    ): ByteArray {
        require(offset >= 0 && length >= 1 && offset + length <= payload.size) {
            "Tagged screen frame payload must be non-empty"
        }
        require(1 + length <= MAX_WS_FRAME_BYTES) {
            "Tagged screen frame (${1 + length} bytes) exceeds 2 MiB limit"
        }
        val frame = ByteArray(1 + length)
        frame[0] = tag
        System.arraycopy(payload, offset, frame, 1, length)
        return frame
    }

    /**
     * Splits an arbitrary raw video stream buffer into `0x01 || chunk` binary WebSocket frames
     * with each chunk `<= maxChunkPayload` bytes (`<= 64 KiB` by default), preserving every byte.
     */
    fun splitAndWrapVideoFrames(
        rawBytes: ByteArray,
        offset: Int = 0,
        length: Int = rawBytes.size - offset,
        maxChunkPayload: Int = MAX_VIDEO_CHUNK_BYTES,
    ): List<ByteArray> {
        require(offset >= 0 && length >= 0 && offset + length <= rawBytes.size) {
            "Invalid slice bounds"
        }
        require(maxChunkPayload in 1 until MAX_WS_FRAME_BYTES) {
            "Invalid maxChunkPayload: $maxChunkPayload"
        }
        if (length == 0) return emptyList()
        val frames = ArrayList<ByteArray>((length + maxChunkPayload - 1) / maxChunkPayload)
        var pos = offset
        val end = offset + length
        while (pos < end) {
            val step = minOf(maxChunkPayload, end - pos)
            frames.add(wrapTaggedFrame(TAG_VIDEO, rawBytes, pos, step))
            pos += step
        }
        return frames
    }

    sealed class InboundFrameResult {
        data class ControlPayload(val payload: ByteArray) : InboundFrameResult()
        object IgnoredControlWhenDisabled : InboundFrameResult()
        data class ProtocolViolation(val closeCode: Int, val reason: String) : InboundFrameResult()
    }

    fun classifyInboundBinaryFrame(frame: ByteArray, controlEnabled: Boolean): InboundFrameResult {
        if (frame.size < 2) {
            return InboundFrameResult.ProtocolViolation(1008, "Screen binary frame must be >= 2 bytes")
        }
        if (frame.size > MAX_WS_FRAME_BYTES) {
            return InboundFrameResult.ProtocolViolation(1009, "Screen binary frame exceeds 2 MiB")
        }
        return when (frame[0]) {
            TAG_CONTROL -> {
                if (!controlEnabled) {
                    InboundFrameResult.IgnoredControlWhenDisabled
                } else {
                    InboundFrameResult.ControlPayload(frame.copyOfRange(1, frame.size))
                }
            }
            TAG_VIDEO -> InboundFrameResult.ProtocolViolation(1008, "Device peer cannot receive 0x01 video frames")
            else -> InboundFrameResult.ProtocolViolation(1008, "Unknown screen frame tag")
        }
    }
}

internal data class ScreenStartParams(
    val sessionId: String,
    val codec: String,
    val maxSize: Int,
    val maxFps: Int,
    val bitRate: Int,
    val control: Boolean,
    val wake: Boolean,
)

internal data class ScreenStopParams(
    val sessionId: String,
)

internal data class ScrcpyStreamHeader(
    val deviceName: String,
    val codecId: Int,
    val codec: String,
    val width: Int,
    val height: Int,
    val rawBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ScrcpyStreamHeader) return false
        return deviceName == other.deviceName &&
            codecId == other.codecId &&
            codec == other.codec &&
            width == other.width &&
            height == other.height &&
            rawBytes.contentEquals(other.rawBytes)
    }

    override fun hashCode(): Int {
        var result = deviceName.hashCode()
        result = 31 * result + codecId
        result = 31 * result + codec.hashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + rawBytes.contentHashCode()
        return result
    }
}

/**
 * Zero-loss in-transit parser for the initial 76-byte `scrcpy-server-v3.3.3` video stream header
 * (`64B NUL-padded UTF-8 device name + 4B BE codecId + 4B BE width + 4B BE height`).
 *
 * Buffers strictly the first 76 bytes across arbitrary read boundaries so invalid/early-EOF
 * encoder failures are detected before emitting `screen.session` `state: "active"`, and emits
 * the complete 76-byte header concatenated with any trailing bytes on completion so downstream
 * consumers receive an unmodified byte-for-byte `scrcpy-server-v3.3.3` stream.
 */
internal class ScrcpyHeaderSniffer {
    sealed class PushResult {
        object NeedMore : PushResult()
        data class HeaderCompleted(
            val header: ScrcpyStreamHeader,
            val intactStreamPrefix: ByteArray,
        ) : PushResult()
        data class PassThrough(val offset: Int, val length: Int) : PushResult()
    }

    private val headerBuffer = ByteArray(ScreenFraming.STREAM_HEADER_BYTES)
    private var collected = 0
    private var parsed: ScrcpyStreamHeader? = null

    fun bytesCollected(): Int = collected

    fun isComplete(): Boolean = parsed != null

    fun headerOrNull(): ScrcpyStreamHeader? = parsed

    fun push(
        chunk: ByteArray,
        offset: Int = 0,
        length: Int = chunk.size - offset,
    ): PushResult {
        require(offset >= 0 && length >= 0 && offset + length <= chunk.size) {
            "Invalid chunk bounds"
        }
        if (parsed != null) {
            return PushResult.PassThrough(offset, length)
        }
        if (length == 0) {
            return PushResult.NeedMore
        }
        val needed = ScreenFraming.STREAM_HEADER_BYTES - collected
        if (length < needed) {
            System.arraycopy(chunk, offset, headerBuffer, collected, length)
            collected += length
            return PushResult.NeedMore
        }

        System.arraycopy(chunk, offset, headerBuffer, collected, needed)
        collected = ScreenFraming.STREAM_HEADER_BYTES
        val header = parseHeader(headerBuffer)
        parsed = header

        val tailLen = length - needed
        val intactPrefix = ByteArray(ScreenFraming.STREAM_HEADER_BYTES + tailLen)
        System.arraycopy(headerBuffer, 0, intactPrefix, 0, ScreenFraming.STREAM_HEADER_BYTES)
        if (tailLen > 0) {
            System.arraycopy(chunk, offset + needed, intactPrefix, ScreenFraming.STREAM_HEADER_BYTES, tailLen)
        }
        return PushResult.HeaderCompleted(header, intactPrefix)
    }

    companion object {
        fun parseHeader(bytes: ByteArray): ScrcpyStreamHeader {
            require(bytes.size >= ScreenFraming.STREAM_HEADER_BYTES) {
                "Expected ${ScreenFraming.STREAM_HEADER_BYTES}-byte scrcpy stream header, got ${bytes.size}"
            }
            var nameLen = 0
            while (nameLen < ScreenFraming.DEVICE_NAME_BYTES && bytes[nameLen] != 0.toByte()) {
                nameLen++
            }
            val deviceName = String(bytes, 0, nameLen, StandardCharsets.UTF_8)
            val codecId = readBeInt32(bytes, 64)
            val codec = when (codecId) {
                ScreenFraming.CODEC_ID_H264 -> "h264"
                ScreenFraming.CODEC_ID_H265 -> "h265"
                0 -> throw IllegalStateException("scrcpy-server disabled video stream")
                1 -> throw IllegalStateException("scrcpy-server video encoder configuration failed")
                else -> throw IllegalStateException("Unsupported scrcpy video codec ID: 0x${Integer.toHexString(codecId)}")
            }
            val width = readBeInt32(bytes, 68)
            val height = readBeInt32(bytes, 72)
            if (width !in 1..8192 || height !in 1..8192) {
                throw IllegalStateException("Invalid scrcpy video dimensions: ${width}x$height")
            }
            return ScrcpyStreamHeader(
                deviceName = deviceName,
                codecId = codecId,
                codec = codec,
                width = width,
                height = height,
                rawBytes = bytes.copyOf(ScreenFraming.STREAM_HEADER_BYTES),
            )
        }

        private fun readBeInt32(buf: ByteArray, offset: Int): Int =
            ((buf[offset].toInt() and 0xff) shl 24) or
                ((buf[offset + 1].toInt() and 0xff) shl 16) or
                ((buf[offset + 2].toInt() and 0xff) shl 8) or
                (buf[offset + 3].toInt() and 0xff)
    }
}
