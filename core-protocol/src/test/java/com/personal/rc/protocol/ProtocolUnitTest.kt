package com.personal.rc.protocol

import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.frame.ProtocolFrame
import com.personal.rc.protocol.frame.ProtocolHeader
import com.personal.rc.protocol.model.ControlSwipe
import com.personal.rc.protocol.model.ControlTap
import com.personal.rc.protocol.model.ControlText
import com.personal.rc.protocol.model.KillRequest
import com.personal.rc.protocol.replay.SlidingWindowFilter
import com.personal.rc.protocol.validator.MessageValidator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolUnitTest {

    @Test
    fun testProtocolHeaderSerializationDeserialization() {
        val originalHeader = ProtocolHeader(
            version = FrameConstants.CURRENT_VERSION,
            category = FrameConstants.CATEGORY_CONTROL,
            type = FrameConstants.TYPE_CONTROL_TAP,
            flags = FrameConstants.FLAG_ENCRYPTED,
            sequenceNumber = 123456789L,
            streamId = 1,
            payloadLength = 48
        )

        val serialized = originalHeader.serialize()
        assertEquals(FrameConstants.HEADER_SIZE_BYTES, serialized.size)

        val deserialized = ProtocolHeader.deserialize(serialized)
        assertEquals(originalHeader.version, deserialized.version)
        assertEquals(originalHeader.category, deserialized.category)
        assertEquals(originalHeader.type, deserialized.type)
        assertEquals(originalHeader.flags, deserialized.flags)
        assertEquals(originalHeader.sequenceNumber, deserialized.sequenceNumber)
        assertEquals(originalHeader.streamId, deserialized.streamId)
        assertEquals(originalHeader.payloadLength, deserialized.payloadLength)
        assertTrue(deserialized.isEncrypted)
    }

    @Test
    fun testProtocolFramePackaging() {
        val payload = "ENCRYPTED_PAYLOAD_BYTES_TEST".toByteArray(Charsets.UTF_8)
        val header = ProtocolHeader(
            category = FrameConstants.CATEGORY_CONTROL,
            type = FrameConstants.TYPE_CONTROL_TEXT,
            flags = FrameConstants.FLAG_ENCRYPTED,
            sequenceNumber = 42L,
            payloadLength = payload.size
        )

        val frame = ProtocolFrame(header, payload)
        val bytes = frame.toByteArray()

        assertEquals(FrameConstants.HEADER_SIZE_BYTES + payload.size, bytes.size)
    }

    @Test
    fun testSlidingWindowFilterInOrderAndDuplicates() {
        val filter = SlidingWindowFilter()

        // In-order packets
        assertTrue(filter.checkAndAdd(0L))
        assertTrue(filter.checkAndAdd(1L))
        assertTrue(filter.checkAndAdd(2L))

        // Duplicate replay
        assertFalse(filter.checkAndAdd(1L))
        assertFalse(filter.checkAndAdd(2L))
        assertFalse(filter.checkAndAdd(0L))

        // Out-of-order within window
        assertTrue(filter.checkAndAdd(5L))
        assertTrue(filter.checkAndAdd(4L))
        assertTrue(filter.checkAndAdd(3L))

        // Duplicate again
        assertFalse(filter.checkAndAdd(4L))

        // Advance window far ahead (> 128)
        assertTrue(filter.checkAndAdd(200L))

        // Old packet should be rejected
        assertFalse(filter.checkAndAdd(5L))
    }

    @Test
    fun testMessageValidators() {
        val validTap = ControlTap(0.5f, 0.5f)
        MessageValidator.validateTap(validTap)

        val validSwipe = ControlSwipe(0.1f, 0.1f, 0.9f, 0.9f, 300L)
        MessageValidator.validateSwipe(validSwipe)

        val validText = ControlText("Hello Android!")
        MessageValidator.validateText(validText)

        val validKill = KillRequest(
            controllerSignature = "SIG_BASE64_MOCK",
            sessionNonce = 100L,
            timestampMs = System.currentTimeMillis(),
            tier = 1
        )
        MessageValidator.validateKillRequest(validKill)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testTapOutOfBoundsValidator() {
        val invalidTap = ControlTap(1.5f, 0.5f)
        MessageValidator.validateTap(invalidTap)
    }
}
