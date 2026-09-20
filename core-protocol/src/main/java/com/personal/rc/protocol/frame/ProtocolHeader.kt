package com.personal.rc.protocol.frame

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Strict 24-byte binary header for all protocol frames.
 */
data class ProtocolHeader(
    val version: Byte = FrameConstants.CURRENT_VERSION,
    val category: Byte,
    val type: Byte,
    val flags: Short = 0,
    val sequenceNumber: Long,
    val streamId: Int = 0,
    val payloadLength: Int
) {
    fun serialize(): ByteArray {
        val buffer = ByteBuffer.allocate(FrameConstants.HEADER_SIZE_BYTES)
        buffer.order(ByteOrder.BIG_ENDIAN)
        buffer.put(FrameConstants.MAGIC_BYTE_0)
        buffer.put(FrameConstants.MAGIC_BYTE_1)
        buffer.put(version)
        buffer.put(0.toByte()) // Reserved
        buffer.put(category)
        buffer.put(type)
        buffer.putShort(flags)
        buffer.putLong(sequenceNumber)
        buffer.putInt(streamId)
        buffer.putInt(payloadLength)
        return buffer.array()
    }

    val isEncrypted: Boolean get() = (flags.toInt() and FrameConstants.FLAG_ENCRYPTED.toInt()) != 0
    val isHandshake: Boolean get() = (flags.toInt() and FrameConstants.FLAG_HANDSHAKE.toInt()) != 0
    val isEmergency: Boolean get() = (flags.toInt() and FrameConstants.FLAG_EMERGENCY.toInt()) != 0

    companion object {
        fun deserialize(bytes: ByteArray): ProtocolHeader {
            require(bytes.size >= FrameConstants.HEADER_SIZE_BYTES) { "Invalid header buffer size: ${bytes.size}" }
            val buffer = ByteBuffer.wrap(bytes, 0, FrameConstants.HEADER_SIZE_BYTES)
            buffer.order(ByteOrder.BIG_ENDIAN)

            val m0 = buffer.get()
            val m1 = buffer.get()
            if (m0 != FrameConstants.MAGIC_BYTE_0 || m1 != FrameConstants.MAGIC_BYTE_1) {
                throw IllegalArgumentException("Invalid magic bytes: $m0, $m1")
            }

            val version = buffer.get()
            if (version != FrameConstants.CURRENT_VERSION) {
                throw IllegalArgumentException("Unsupported protocol version: $version")
            }

            buffer.get() // Reserved
            val category = buffer.get()
            val type = buffer.get()
            val flags = buffer.short
            val seq = buffer.long
            val streamId = buffer.int
            val payloadLen = buffer.int

            val maxAllowed = if (category == FrameConstants.CATEGORY_SCREEN || category == FrameConstants.CATEGORY_MEDIA) {
                FrameConstants.MAX_MEDIA_PAYLOAD_SIZE
            } else {
                FrameConstants.MAX_CONTROL_PAYLOAD_SIZE
            }

            if (payloadLen < 0 || payloadLen > maxAllowed) {
                throw IllegalArgumentException("Payload length out of bounds: $payloadLen (max: $maxAllowed)")
            }

            return ProtocolHeader(
                version = version,
                category = category,
                type = type,
                flags = flags,
                sequenceNumber = seq,
                streamId = streamId,
                payloadLength = payloadLen
            )
        }
    }
}
