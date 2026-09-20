package com.personal.rc.protocol.frame

/**
 * Complete framed message containing header and payload bytes.
 */
data class ProtocolFrame(
    val header: ProtocolHeader,
    val payload: ByteArray
) {
    init {
        require(payload.size == header.payloadLength) {
            "Payload size mismatch: expected ${header.payloadLength}, got ${payload.size}"
        }
    }

    fun toByteArray(): ByteArray {
        val headerBytes = header.serialize()
        val completeFrame = ByteArray(headerBytes.size + payload.size)
        System.arraycopy(headerBytes, 0, completeFrame, 0, headerBytes.size)
        System.arraycopy(payload, 0, completeFrame, headerBytes.size, payload.size)
        return completeFrame
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as ProtocolFrame
        return header == other.header && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = header.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}
