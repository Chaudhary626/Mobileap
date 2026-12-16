package com.personal.rc.protocol

import com.personal.rc.crypto.noise.NoiseCipherState
import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.frame.ProtocolFrame
import com.personal.rc.protocol.frame.ProtocolFrameCodec
import com.personal.rc.protocol.frame.ProtocolHeader
import com.personal.rc.protocol.model.ControlGlobalAction
import com.personal.rc.protocol.model.ControlKey
import com.personal.rc.protocol.model.ControlSwipe
import com.personal.rc.protocol.model.ControlTap
import com.personal.rc.protocol.model.ControlText
import com.personal.rc.protocol.model.KillRequest
import com.personal.rc.protocol.model.ProtocolMessage
import com.personal.rc.protocol.model.ScreenConfig
import com.personal.rc.protocol.model.ScreenStreamControl
import com.personal.rc.protocol.replay.SlidingWindowFilter
import com.personal.rc.protocol.validator.MessageValidator
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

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
        assertFalse(deserialized.isHandshake)
        assertFalse(deserialized.isEmergency)
    }

    @Test
    fun testProtocolHeaderFlags() {
        val header = ProtocolHeader(
            category = FrameConstants.CATEGORY_HEARTBEAT,
            type = FrameConstants.TYPE_HEARTBEAT_PING,
            flags = (FrameConstants.FLAG_ENCRYPTED.toInt() or FrameConstants.FLAG_HANDSHAKE.toInt() or FrameConstants.FLAG_EMERGENCY.toInt()).toShort(),
            sequenceNumber = 1L,
            payloadLength = 0
        )
        assertTrue(header.isEncrypted)
        assertTrue(header.isHandshake)
        assertTrue(header.isEmergency)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testProtocolHeaderInvalidMagicBytes() {
        val bytes = ByteArray(FrameConstants.HEADER_SIZE_BYTES)
        bytes[0] = 0x00
        bytes[1] = 0x00
        ProtocolHeader.deserialize(bytes)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testProtocolHeaderUnsupportedVersion() {
        val header = ProtocolHeader(
            version = 99.toByte(),
            category = FrameConstants.CATEGORY_CONTROL,
            type = FrameConstants.TYPE_CONTROL_TAP,
            sequenceNumber = 1L,
            payloadLength = 10
        )
        val bytes = header.serialize()
        ProtocolHeader.deserialize(bytes)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testProtocolHeaderControlPayloadOverflow() {
        val header = ProtocolHeader(
            category = FrameConstants.CATEGORY_CONTROL,
            type = FrameConstants.TYPE_CONTROL_TAP,
            sequenceNumber = 1L,
            payloadLength = FrameConstants.MAX_CONTROL_PAYLOAD_SIZE + 1
        )
        val bytes = header.serialize()
        ProtocolHeader.deserialize(bytes)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testProtocolHeaderMediaPayloadOverflow() {
        val header = ProtocolHeader(
            category = FrameConstants.CATEGORY_SCREEN,
            type = FrameConstants.TYPE_SCREEN_FRAME,
            sequenceNumber = 1L,
            payloadLength = FrameConstants.MAX_MEDIA_PAYLOAD_SIZE + 1
        )
        val bytes = header.serialize()
        ProtocolHeader.deserialize(bytes)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testProtocolHeaderBufferTooShort() {
        val bytes = ByteArray(10)
        ProtocolHeader.deserialize(bytes)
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

        // Old packet behind window edge (< 200 - 127 = 73) should be rejected
        assertFalse(filter.checkAndAdd(5L))
        assertFalse(filter.checkAndAdd(72L))
    }

    @Test
    fun testSlidingWindowFilterBoundaryEdge() {
        val filter = SlidingWindowFilter()
        assertTrue(filter.checkAndAdd(1000L))

        // Exactly at trailing edge: 1000 - 127 = 873 -> should be allowed once
        assertTrue(filter.checkAndAdd(873L))
        assertFalse(filter.checkAndAdd(873L)) // replay rejected

        // One step behind trailing edge: 1000 - 128 = 872 -> rejected
        assertFalse(filter.checkAndAdd(872L))
    }

    @Test
    fun testProtocolFrameCodecStreamRoundtrip() {
        val key = ByteArray(32) { (it + 10).toByte() }
        val senderCipher = NoiseCipherState(key)
        val receiverCipher = NoiseCipherState(key)

        val codec = ProtocolFrameCodec()
        val plaintext = "ACTION_PERFORM_SWIPE".toByteArray(Charsets.UTF_8)

        val outputStream = ByteArrayOutputStream()
        codec.writeEncryptedFrame(
            outputStream = outputStream,
            category = FrameConstants.CATEGORY_CONTROL,
            type = FrameConstants.TYPE_CONTROL_SWIPE,
            streamId = 0,
            cipherState = senderCipher,
            plaintextPayload = plaintext
        )

        val frameBytes = outputStream.toByteArray()
        val inputStream = ByteArrayInputStream(frameBytes)

        val (header, decryptedPayload) = codec.readDecryptedFrame(inputStream, receiverCipher)
        assertEquals(FrameConstants.CATEGORY_CONTROL, header.category)
        assertEquals(FrameConstants.TYPE_CONTROL_SWIPE, header.type)
        assertEquals(0L, header.sequenceNumber)
        assertArrayEquals(plaintext, decryptedPayload)
    }

    @Test(expected = SecurityException::class)
    fun testProtocolFrameCodecReplayAttackThrowsSecurityException() {
        val key = ByteArray(32) { (it + 10).toByte() }
        val senderCipher = NoiseCipherState(key)
        val receiverCipher = NoiseCipherState(key)

        val codec = ProtocolFrameCodec()
        val plaintext = "REPEATABLE_ACTION".toByteArray(Charsets.UTF_8)

        val outputStream = ByteArrayOutputStream()
        codec.writeEncryptedFrame(
            outputStream = outputStream,
            category = FrameConstants.CATEGORY_CONTROL,
            type = FrameConstants.TYPE_CONTROL_TAP,
            streamId = 0,
            cipherState = senderCipher,
            plaintextPayload = plaintext
        )

        val frameBytes = outputStream.toByteArray()

        // First read succeeds
        codec.readDecryptedFrame(ByteArrayInputStream(frameBytes), receiverCipher)

        // Second read of the EXACT same frame sequence number must throw SecurityException
        codec.readDecryptedFrame(ByteArrayInputStream(frameBytes), receiverCipher)
    }

    @Test
    fun testMessageValidators() {
        val validTap = ControlTap(0.5f, 0.5f)
        MessageValidator.validateTap(validTap)

        val validSwipe = ControlSwipe(0.1f, 0.1f, 0.9f, 0.9f, 300L)
        MessageValidator.validateSwipe(validSwipe)

        val validText = ControlText("Hello Android!")
        MessageValidator.validateText(validText)

        val validConfig = ScreenConfig(1080, 2400, 420, 0)
        MessageValidator.validateScreenConfig(validConfig)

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

    @Test(expected = IllegalArgumentException::class)
    fun testTapNegativeBoundsValidator() {
        val invalidTap = ControlTap(-0.1f, 0.5f)
        MessageValidator.validateTap(invalidTap)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testSwipeOutOfBoundsValidator() {
        val invalidSwipe = ControlSwipe(0.0f, 1.2f, 0.5f, 0.5f, 200L)
        MessageValidator.validateSwipe(invalidSwipe)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testSwipeDurationTooShortValidator() {
        val invalidSwipe = ControlSwipe(0.0f, 0.0f, 0.5f, 0.5f, 5L)
        MessageValidator.validateSwipe(invalidSwipe)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testSwipeDurationTooLongValidator() {
        val invalidSwipe = ControlSwipe(0.0f, 0.0f, 0.5f, 0.5f, 10000L)
        MessageValidator.validateSwipe(invalidSwipe)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testTextLengthLimitValidator() {
        val longText = "A".repeat(1001)
        MessageValidator.validateText(ControlText(longText))
    }

    @Test(expected = IllegalArgumentException::class)
    fun testScreenConfigResolutionOutOfBounds() {
        MessageValidator.validateScreenConfig(ScreenConfig(100, 100, 400, 0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun testKillRequestClockSkewTooHigh() {
        val staleKill = KillRequest(
            controllerSignature = "SIG_VALID",
            sessionNonce = 1L,
            timestampMs = System.currentTimeMillis() - 120_000L, // 2 minutes in past
            tier = 1
        )
        MessageValidator.validateKillRequest(staleKill)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testKillRequestInvalidTier() {
        val invalidKill = KillRequest(
            controllerSignature = "SIG_VALID",
            sessionNonce = 1L,
            timestampMs = System.currentTimeMillis(),
            tier = 99
        )
        MessageValidator.validateKillRequest(invalidKill)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testKillRequestMissingSignature() {
        val noSigKill = KillRequest(
            controllerSignature = "   ",
            sessionNonce = 1L,
            timestampMs = System.currentTimeMillis(),
            tier = 1
        )
        MessageValidator.validateKillRequest(noSigKill)
    }

    @Test
    fun testMessageAuthorizerAllowedCategories() {
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_PAIRING, FrameConstants.TYPE_PAIR_REQUEST)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_AUTH, FrameConstants.TYPE_AUTH_HANDSHAKE_INIT)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_HEARTBEAT, FrameConstants.TYPE_HEARTBEAT_PING)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_SYSTEM, 1)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_KILL, FrameConstants.TYPE_KILL_REQUEST)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_CLOSE, FrameConstants.TYPE_SESSION_CLOSE)

        // Unlocked Control types
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_CONTROL, FrameConstants.TYPE_CONTROL_TAP)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_CONTROL, FrameConstants.TYPE_CONTROL_SWIPE)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_CONTROL, FrameConstants.TYPE_CONTROL_KEY)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_CONTROL, FrameConstants.TYPE_CONTROL_TEXT)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_CONTROL, FrameConstants.TYPE_CONTROL_GLOBAL_ACTION)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_CONTROL, FrameConstants.TYPE_CONTROL_MODE)

        // Unlocked Screen & Audio types
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_SCREEN, FrameConstants.TYPE_SCREEN_CONFIG)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_SCREEN, FrameConstants.TYPE_SCREEN_FRAME)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_SCREEN, FrameConstants.TYPE_SCREEN_CONTROL)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_SCREEN, FrameConstants.TYPE_RECORDING_STATE)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_SCREEN, FrameConstants.TYPE_REVOKE_CAST)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_AUDIO, FrameConstants.TYPE_AUDIO_CONTROL)
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_AUDIO, FrameConstants.TYPE_AUDIO_FRAME)
    }

    @Test(expected = SecurityException::class)
    fun testMessageAuthorizerRejectsUnknownControlType() {
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_CONTROL, 99.toByte())
    }

    @Test(expected = SecurityException::class)
    fun testMessageAuthorizerRejectsUnknownScreenType() {
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_SCREEN, 99.toByte())
    }

    @Test(expected = SecurityException::class)
    fun testMessageAuthorizerRejectsUnknownAudioType() {
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_AUDIO, 99.toByte())
    }

    @Test(expected = SecurityException::class)
    fun testMessageAuthorizerRejectsMediaCategory() {
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_MEDIA, 1)
    }

    @Test(expected = SecurityException::class)
    fun testMessageAuthorizerRejectsFileCategory() {
        MessageValidator.authorizeCategoryAndType(FrameConstants.CATEGORY_FILE, 1)
    }

    @Test
    fun testControlKeyValidationPasses() {
        MessageValidator.validateKey(ControlKey(0))
        MessageValidator.validateKey(ControlKey(4)) // KEYCODE_BACK
        MessageValidator.validateKey(ControlKey(350))
    }

    @Test(expected = IllegalArgumentException::class)
    fun testControlKeyNegativeRejected() {
        MessageValidator.validateKey(ControlKey(-1))
    }

    @Test(expected = IllegalArgumentException::class)
    fun testControlKeyOutOfRangeRejected() {
        MessageValidator.validateKey(ControlKey(351))
    }

    @Test
    fun testControlGlobalActionValidationPasses() {
        MessageValidator.validateGlobalAction(ControlGlobalAction(ControlGlobalAction.ACTION_BACK))
        MessageValidator.validateGlobalAction(ControlGlobalAction(ControlGlobalAction.ACTION_HOME))
        MessageValidator.validateGlobalAction(ControlGlobalAction(ControlGlobalAction.ACTION_RECENTS))
        MessageValidator.validateGlobalAction(ControlGlobalAction(ControlGlobalAction.ACTION_NOTIFICATIONS))
        MessageValidator.validateGlobalAction(ControlGlobalAction(ControlGlobalAction.ACTION_LOCK_SCREEN))
    }

    @Test(expected = IllegalArgumentException::class)
    fun testControlGlobalActionUnsupportedRejected() {
        MessageValidator.validateGlobalAction(ControlGlobalAction(99))
    }

    @Test
    fun testScreenStreamControlValidationPasses() {
        MessageValidator.validateScreenStreamControl(ScreenStreamControl(start = true))
        MessageValidator.validateScreenStreamControl(
            ScreenStreamControl(start = false, maxFps = 60, bitrateBps = 5_000_000, scale = 1.0f)
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun testScreenStreamControlInvalidFpsRejected() {
        MessageValidator.validateScreenStreamControl(ScreenStreamControl(start = true, maxFps = 0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun testScreenStreamControlInvalidBitrateRejected() {
        MessageValidator.validateScreenStreamControl(ScreenStreamControl(start = true, bitrateBps = 50_000))
    }

    @Test(expected = IllegalArgumentException::class)
    fun testScreenStreamControlInvalidScaleRejected() {
        MessageValidator.validateScreenStreamControl(ScreenStreamControl(start = true, scale = 1.5f))
    }

    @Test(expected = SecurityException::class)
    fun testProtocolFrameCodecRejectsUnencryptedFrameInSession() {
        val key = ByteArray(32) { (it + 10).toByte() }
        val receiverCipher = NoiseCipherState(key)
        val codec = ProtocolFrameCodec()

        val payload = "UNENCRYPTED_ATTACK".toByteArray(Charsets.UTF_8)
        val header = ProtocolHeader(
            category = FrameConstants.CATEGORY_CONTROL,
            type = FrameConstants.TYPE_CONTROL_TAP,
            flags = 0, // FLAG_ENCRYPTED is NOT set
            sequenceNumber = 0L,
            payloadLength = payload.size
        )
        val frameBytes = ProtocolFrame(header, payload).toByteArray()

        codec.readDecryptedFrame(ByteArrayInputStream(frameBytes), receiverCipher)
    }

    @Test
    fun testControlGlobalActionAndScreenStreamControlSerializationRoundtrip() {
        val json = Json { ignoreUnknownKeys = true }

        val actionMsg: ProtocolMessage = ControlGlobalAction(ControlGlobalAction.ACTION_HOME)
        val encodedAction = json.encodeToString(actionMsg)
        val decodedAction = json.decodeFromString<ControlGlobalAction>(encodedAction)
        assertEquals(ControlGlobalAction.ACTION_HOME, decodedAction.action)

        val streamMsg: ProtocolMessage = ScreenStreamControl(start = true, maxFps = 30, bitrateBps = 2_000_000, scale = 0.75f)
        val encodedStream = json.encodeToString(streamMsg)
        val decodedStream = json.decodeFromString<ScreenStreamControl>(encodedStream)
        assertEquals(true, decodedStream.start)
        assertEquals(30, decodedStream.maxFps)
        assertEquals(2_000_000, decodedStream.bitrateBps)
        assertEquals(0.75f, decodedStream.scale)
    }

    @Test
    fun testPhase2AuthHandshakeInitValidation() {
        val validInit = com.personal.rc.protocol.model.AuthHandshakeInit(
            ephemeralPubKey = "EPH_KEY_B64",
            timestampMs = System.currentTimeMillis(),
            signature = "SIG_B64"
        )
        MessageValidator.validateAuthHandshakeInit(validInit)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testPhase2AuthHandshakeInitClockSkewRejected() {
        val staleInit = com.personal.rc.protocol.model.AuthHandshakeInit(
            ephemeralPubKey = "EPH_KEY_B64",
            timestampMs = System.currentTimeMillis() - 120_000L,
            signature = "SIG_B64"
        )
        MessageValidator.validateAuthHandshakeInit(staleInit)
    }

    @Test
    fun testPhase2RekeyMessagesValidation() {
        val validReq = com.personal.rc.protocol.model.RekeyRequest(
            ephemeralPubKey = "EPH_KEY_B64",
            nonce = "NONCE_B64",
            timestampMs = System.currentTimeMillis()
        )
        MessageValidator.validateRekeyRequest(validReq)

        val validResp = com.personal.rc.protocol.model.RekeyResponse(
            ephemeralPubKey = "EPH_KEY_B64",
            nonce = "NONCE_B64",
            timestampMs = System.currentTimeMillis()
        )
        MessageValidator.validateRekeyResponse(validResp)
    }

    @Test
    fun testPhase2HeartbeatValidation() {
        val now = System.currentTimeMillis()
        val ping = com.personal.rc.protocol.model.HeartbeatPing(timestampMs = now)
        MessageValidator.validateHeartbeatPing(ping)

        val pong = com.personal.rc.protocol.model.HeartbeatPong(echoTimestampMs = now)
        MessageValidator.validateHeartbeatPong(pong)
    }

    @Test
    fun testRecordingStateMessageSerializationRoundtrip() {
        val json = Json { ignoreUnknownKeys = true }
        val msg: ProtocolMessage = com.personal.rc.protocol.model.RecordingStateMessage(enabled = true)
        val encoded = json.encodeToString(msg)
        val decoded = json.decodeFromString<com.personal.rc.protocol.model.RecordingStateMessage>(encoded)
        assertEquals(true, decoded.enabled)
    }

    @Test
    fun testControlModeAndAudioMessagesValidationAndRoundtrip() {
        val json = Json { ignoreUnknownKeys = true }

        val ctrlMode: ProtocolMessage = com.personal.rc.protocol.model.ControlModeMessage(enabled = false)
        val decodedCtrl = json.decodeFromString<com.personal.rc.protocol.model.ControlModeMessage>(
            json.encodeToString(ctrlMode)
        )
        assertEquals(false, decodedCtrl.enabled)

        val audioCtrl = com.personal.rc.protocol.model.AudioControlMessage(enabled = true, sampleRateHz = 16_000)
        MessageValidator.validateAudioControl(audioCtrl)
        val decodedAudioCtrl = json.decodeFromString<com.personal.rc.protocol.model.AudioControlMessage>(
            json.encodeToString(audioCtrl as ProtocolMessage)
        )
        assertEquals(true, decodedAudioCtrl.enabled)
        assertEquals(16_000, decodedAudioCtrl.sampleRateHz)

        val pcm = ByteArray(2048) { (it % 127).toByte() }
        val audioFrame = com.personal.rc.protocol.model.AudioFrameMessage(
            timestampUs = 987_654_321L,
            pcmBytes = pcm
        )
        val binary = audioFrame.encodeToBinary()
        val decodedFrame = com.personal.rc.protocol.model.AudioFrameMessage.decodeFromBinary(binary)
        assertEquals(audioFrame, decodedFrame)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testAudioControlOutOfRangeSampleRateRejected() {
        MessageValidator.validateAudioControl(
            com.personal.rc.protocol.model.AudioControlMessage(enabled = true, sampleRateHz = 4_000)
        )
    }

    @Test
    fun testRevokeCastMessageSerializationRoundtrip() {
        val json = Json { ignoreUnknownKeys = true }
        val msg: ProtocolMessage = com.personal.rc.protocol.model.RevokeCastMessage(reason = "Controller stopped cast")
        val encoded = json.encodeToString(msg)
        val decoded = json.decodeFromString<com.personal.rc.protocol.model.RevokeCastMessage>(encoded)
        assertEquals("Controller stopped cast", decoded.reason)
    }
}
