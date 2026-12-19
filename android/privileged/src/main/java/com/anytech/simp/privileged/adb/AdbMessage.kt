package com.anytech.simp.privileged.adb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

internal class AdbMessage(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val dataLength: Int,
    val dataChecksum: Int,
    val magic: Int,
    val data: ByteArray?,
) {
    constructor(command: Int, arg0: Int, arg1: Int, text: String) : this(
        command = command,
        arg0 = arg0,
        arg1 = arg1,
        data = "$text\u0000".toByteArray(StandardCharsets.UTF_8),
    )

    constructor(command: Int, arg0: Int, arg1: Int, data: ByteArray?) : this(
        command = command,
        arg0 = arg0,
        arg1 = arg1,
        dataLength = data?.size ?: 0,
        dataChecksum = checksum(data),
        magic = command.inv(),
        data = data,
    )

    fun validate(): Boolean {
        if (command != magic.inv()) return false
        if (dataLength < 0 || dataLength > AdbProtocol.MAX_ACCEPTABLE_PAYLOAD) return false
        val actualLen = data?.size ?: 0
        if (actualLen != dataLength) return false
        if (dataLength != 0 && checksum(data) != dataChecksum) return false
        return true
    }

    fun validateOrThrow() {
        require(validate()) { "Invalid ADB message: ${toStringShort()}" }
    }

    fun toByteArray(): ByteArray {
        val payloadSize = data?.size ?: 0
        return ByteBuffer.allocate(HEADER_LENGTH + payloadSize)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                putInt(command)
                putInt(arg0)
                putInt(arg1)
                putInt(dataLength)
                putInt(dataChecksum)
                putInt(magic)
                if (data != null) put(data)
            }
            .array()
    }

    fun toStringShort(): String {
        val cmdName = when (command) {
            AdbProtocol.A_SYNC -> "A_SYNC"
            AdbProtocol.A_CNXN -> "A_CNXN"
            AdbProtocol.A_AUTH -> "A_AUTH"
            AdbProtocol.A_OPEN -> "A_OPEN"
            AdbProtocol.A_OKAY -> "A_OKAY"
            AdbProtocol.A_CLSE -> "A_CLSE"
            AdbProtocol.A_WRTE -> "A_WRTE"
            AdbProtocol.A_STLS -> "A_STLS"
            else -> "0x${Integer.toHexString(command)}"
        }
        return "command=$cmdName, arg0=$arg0, arg1=$arg1, len=$dataLength"
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AdbMessage) return false
        if (command != other.command || arg0 != other.arg0 || arg1 != other.arg1) return false
        if (dataLength != other.dataLength || dataChecksum != other.dataChecksum || magic != other.magic) return false
        return (data == null && other.data == null) || (data != null && other.data != null && data.contentEquals(other.data))
    }

    override fun hashCode(): Int {
        var result = command
        result = 31 * result + arg0
        result = 31 * result + arg1
        result = 31 * result + dataLength
        result = 31 * result + dataChecksum
        result = 31 * result + magic
        result = 31 * result + (data?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        const val HEADER_LENGTH = 24

        internal fun checksum(data: ByteArray?): Int {
            if (data == null) return 0
            var sum = 0
            for (b in data) {
                sum += b.toInt() and 0xff
            }
            return sum
        }
    }
}
