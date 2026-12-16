package com.personal.rc.agent.screen

import android.util.Log
import com.personal.rc.network.session.AuthenticatedSessionManager
import com.personal.rc.protocol.frame.FrameConstants
import com.personal.rc.protocol.model.ScreenConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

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
    val session: AuthenticatedSessionManager,
    scope: CoroutineScope
) : EncodedFrameSink {

    companion object {
        private const val TAG = "LiveSessionFrameSink"
    }

    // Conflated capacity=1 queue ensures slow mobile/relay links always send the newest P-frame
    // instead of building stale lag, while keyframes and SPS/PPS are sent directly & reliably.
    private val latestDeltaFrameChannel = Channel<ByteArray>(
        capacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val deltaDrainJob: Job = scope.launch(Dispatchers.IO) {
        try {
            for (frameBytes in latestDeltaFrameChannel) {
                if (!session.isEstablished) break
                try {
                    session.sendRawFrame(
                        category = FrameConstants.CATEGORY_SCREEN,
                        type = FrameConstants.TYPE_SCREEN_FRAME,
                        streamId = 1,
                        rawPayload = frameBytes
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed sending conflated video frame: ${e.message}")
                    if (!session.isEstablished) break
                }
            }
        } catch (_: CancellationException) {
        }
    }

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
        if (isKeyFrame) {
            cachedCodecConfig?.let { spsPps ->
                session.sendRawFrame(
                    category = FrameConstants.CATEGORY_SCREEN,
                    type = FrameConstants.TYPE_SCREEN_FRAME,
                    streamId = 1,
                    rawPayload = spsPps
                )
            }
            session.sendRawFrame(
                category = FrameConstants.CATEGORY_SCREEN,
                type = FrameConstants.TYPE_SCREEN_FRAME,
                streamId = 1,
                rawPayload = packet
            )
        } else {
            latestDeltaFrameChannel.trySend(packet)
        }
    }

    override fun close() {
        latestDeltaFrameChannel.close()
        deltaDrainJob.cancel()
    }
}
