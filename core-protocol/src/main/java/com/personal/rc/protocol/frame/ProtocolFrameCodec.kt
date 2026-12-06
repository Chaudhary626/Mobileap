package com.personal.rc.protocol.frame

import com.personal.rc.crypto.noise.NoiseCipherState
import com.personal.rc.protocol.replay.SlidingWindowFilter
import java.io.InputStream
import java.io.OutputStream

/**
 * Encodes and decodes encrypted protocol frames over stream transports.
 */
class ProtocolFrameCodec(
    private val slidingWindowFilter: SlidingWindowFilter = SlidingWindowFilter()
) {

    /**
     * Serializes, encrypts, and writes a frame to an OutputStream.
     */
    fun writeEncryptedFrame(
        outputStream: OutputStream,
        category: Byte,
        type: Byte,
        streamId: Int,
        cipherState: NoiseCipherState,
        plaintextPayload: ByteArray
    ) {
        val (seq, ciphertext) = cipherState.encrypt(null, plaintextPayload)

        val header = ProtocolHeader(
            category = category,
            type = type,
            flags = FrameConstants.FLAG_ENCRYPTED,
            sequenceNumber = seq,
            streamId = streamId,
            payloadLength = ciphertext.size
        )

        val frame = ProtocolFrame(header, ciphertext)
        outputStream.write(frame.toByteArray())
        outputStream.flush()
    }

    /**
     * Reads, validates, checks anti-replay, and decrypts a frame from an InputStream.
     */
    fun readDecryptedFrame(
        inputStream: InputStream,
        cipherState: NoiseCipherState
    ): Pair<ProtocolHeader, ByteArray> {
        val headerBytes = ByteArray(FrameConstants.HEADER_SIZE_BYTES)
        readFully(inputStream, headerBytes)

        val header = ProtocolHeader.deserialize(headerBytes)

        val payload = ByteArray(header.payloadLength)
        readFully(inputStream, payload)

        if (!header.isEncrypted) {
            throw SecurityException(
                "Unencrypted frame rejected in encrypted session (category=${header.category}, type=${header.type}, flags=${header.flags})"
            )
        }

        // Anti-replay check
        if (!slidingWindowFilter.checkAndAdd(header.sequenceNumber)) {
            throw SecurityException("Replay or duplicate sequence number detected: ${header.sequenceNumber}")
        }

        val decryptedPayload = cipherState.decrypt(
            sequenceNumber = header.sequenceNumber,
            associatedData = null,
            ciphertextWithTag = payload
        )
        return Pair(header, decryptedPayload)
    }

    private fun readFully(inputStream: InputStream, buffer: ByteArray) {
        var bytesRead = 0
        while (bytesRead < buffer.size) {
            val count = inputStream.read(buffer, bytesRead, buffer.size - bytesRead)
            if (count == -1) {
                throw java.io.EOFException("Unexpected end of stream while reading frame")
            }
            bytesRead += count
        }
    }
}
