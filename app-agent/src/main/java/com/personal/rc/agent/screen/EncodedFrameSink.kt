package com.personal.rc.agent.screen

import com.personal.rc.network.session.AuthenticatedSessionManager
import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.model.ScreenConfig

/**
 * Abstraction for consuming encoded screen configuration and H.264 packets so
 * ScreenStreamEncoder can hot-swap between LiveSessionFrameSink and VaultPushFrameSink
 * without restarting MediaProjection or VirtualDisplay.
 */
interface EncodedFrameSink {
    val isActive: Boolean
    suspend fun onConfig(config: ScreenConfig)
    suspend fun onCodecConfigPacket(packet: ByteArray)
    suspend fun onVideoFramePacket(packet: ByteArray, isKeyFrame: Boolean, cachedCodecConfig: ByteArray?)
    fun close() {}
}

class LiveSessionFrameSink(
    private val session: AuthenticatedSessionManager
) : EncodedFrameSink {

    override val isActive: Boolean
        get() = session.isEstablished

    override suspend fun onConfig(config: ScreenConfig) {
        if (!session.isEstablished) return
        session.sendMessage(
            category = FrameConstants.CATEGORY_SCREEN,
            type = FrameConstants.TYPE_SCREEN_CONFIG,
            message = config
        )
    }

    override suspend fun onCodecConfigPacket(packet: ByteArray) {
        if (!session.isEstablished) return
        session.sendRawFrame(
            category = FrameConstants.CATEGORY_SCREEN,
            type = FrameConstants.TYPE_SCREEN_FRAME,
            streamId = 1,
            rawPayload = packet
        )
    }

    override suspend fun onVideoFramePacket(
        packet: ByteArray,
        isKeyFrame: Boolean,
        cachedCodecConfig: ByteArray?
    ) {
        if (!session.isEstablished) return
        if (isKeyFrame && cachedCodecConfig != null) {
            session.sendRawFrame(
                category = FrameConstants.CATEGORY_SCREEN,
                type = FrameConstants.TYPE_SCREEN_FRAME,
                streamId = 1,
                rawPayload = cachedCodecConfig
            )
        }
        session.trySendVideoFrame(packet)
    }
}
