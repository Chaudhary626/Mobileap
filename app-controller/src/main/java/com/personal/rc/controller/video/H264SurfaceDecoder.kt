package com.personal.rc.controller.video

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.personal.rc.protocol.model.ScreenConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * Hardware-accelerated H.264 MediaCodec decoder bound to a SurfaceView's Surface,
 * with automatic 1500ms stall watchdog and surface-recreation keyframe recovery.
 */
class H264SurfaceDecoder {

    companion object {
        private const val TAG = "H264SurfaceDecoder"
        const val FLAG_KEY_FRAME: Byte = 0x01
        const val FLAG_CODEC_CONFIG: Byte = 0x02
        const val FRAME_HEADER_SIZE_BYTES = 9 // 8-byte presentationTimeUs + 1-byte flags
        private const val FRAME_GAP_THRESHOLD_US = 1_500_000L
        private const val FREEZE_WATCHDOG_MS = 1_500L
        private const val WATCHDOG_POLL_MS = 500L
    }

    private val codecLock = Any()
    private val decoderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isReleased = AtomicBoolean(false)

    private var mediaCodec: MediaCodec? = null
    private var currentSurface: Surface? = null
    private var currentConfig: ScreenConfig? = null
    private var cachedCodecConfig: ByteArray? = null
    private var drainJob: Job? = null
    private var watchdogJob: Job? = null
    private var awaitingKeyFrame: Boolean = true
    private var lastPtsUs: Long = -1L

    @Volatile
    private var lastRenderedFrameTimeMs: Long = 0L

    @Volatile
    private var lastKeyFrameRequestTimeMs: Long = 0L

    @Volatile
    var onKeyFrameNeeded: (() -> Unit)? = null

    fun msSinceLastRender(): Long {
        val last = lastRenderedFrameTimeMs
        return if (last == 0L) 0L else System.currentTimeMillis() - last
    }

    fun isActiveAndAttached(): Boolean {
        return synchronized(codecLock) {
            !isReleased.get() && currentSurface?.isValid == true && currentConfig != null
        }
    }

    fun attachSurface(surface: Surface) {
        var shouldRequestKeyFrame = false
        synchronized<Unit>(codecLock) {
            if (isReleased.get()) return
            if (currentSurface !== surface || mediaCodec == null) {
                stopCodecLocked()
                currentSurface = surface
                tryStartCodecLocked()
                val codec = mediaCodec
                val csd0 = cachedCodecConfig
                if (codec != null && csd0 != null) {
                    feedCodecConfigLocked(codec, csd0)
                    shouldRequestKeyFrame = true
                } else if (currentConfig != null) {
                    shouldRequestKeyFrame = true
                }
            }
        }
        startWatchdogIfNeeded()
        if (shouldRequestKeyFrame) {
            requestKeyFrameIfAllowed()
        }
    }

    fun detachSurface() {
        synchronized(codecLock) {
            stopCodecLocked()
            currentSurface = null
        }
    }

    fun updateConfig(config: ScreenConfig) {
        synchronized<Unit>(codecLock) {
            if (isReleased.get()) return
            if (currentConfig == config && mediaCodec != null) return
            currentConfig = config
            stopCodecLocked()
            tryStartCodecLocked()
        }
        startWatchdogIfNeeded()
    }

    fun feedFrame(rawPacket: ByteArray) {
        if (isReleased.get() || rawPacket.size <= FRAME_HEADER_SIZE_BYTES) return

        val headerBuf = ByteBuffer.wrap(rawPacket, 0, FRAME_HEADER_SIZE_BYTES).order(ByteOrder.BIG_ENDIAN)
        val ptsUs = headerBuf.long
        val flags = headerBuf.get()
        val nalBytes = rawPacket.copyOfRange(FRAME_HEADER_SIZE_BYTES, rawPacket.size)

        val isKeyFrame = (flags.toInt() and FLAG_KEY_FRAME.toInt()) != 0
        val isCodecConfig = (flags.toInt() and FLAG_CODEC_CONFIG.toInt()) != 0

        synchronized<Unit>(codecLock) {
            if (isReleased.get()) return

            if (isCodecConfig) {
                cachedCodecConfig = nalBytes
                if (mediaCodec == null) {
                    tryStartCodecLocked()
                    return
                }
            } else {
                if (mediaCodec == null) {
                    tryStartCodecLocked()
                    if (mediaCodec == null) {
                        return
                    }
                }
                if (!isKeyFrame && lastPtsUs >= 0L && (ptsUs < lastPtsUs || (ptsUs - lastPtsUs) > FRAME_GAP_THRESHOLD_US)) {
                    awaitingKeyFrame = true
                }
                if (awaitingKeyFrame) {
                    if (!isKeyFrame) {
                        return
                    }
                    awaitingKeyFrame = false
                }
            }

            val codec = mediaCodec ?: return
            try {
                val inputIndex = codec.dequeueInputBuffer(10_000L)
                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex)
                    if (inputBuffer != null) {
                        inputBuffer.clear()
                        inputBuffer.put(nalBytes)
                        var codecFlags = 0
                        if (isKeyFrame) codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                        if (isCodecConfig) codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                        codec.queueInputBuffer(inputIndex, 0, nalBytes.size, 0L, codecFlags)
                        if (!isCodecConfig) {
                            lastPtsUs = ptsUs
                        }
                    } else if (!isCodecConfig) {
                        awaitingKeyFrame = true
                    }
                } else if (!isCodecConfig) {
                    awaitingKeyFrame = true
                }
            } catch (e: IllegalStateException) {
                Log.w(TAG, "MediaCodec illegal state while queueing frame, resetting: ${e.message}")
                stopCodecLocked()
            } catch (e: Exception) {
                Log.w(TAG, "Error feeding frame to MediaCodec: ${e.message}")
            }
        }
    }

    private fun startWatchdogIfNeeded() {
        if (watchdogJob?.isActive == true || isReleased.get()) return
        watchdogJob = decoderScope.launch {
            while (isActive && !isReleased.get()) {
                delay(WATCHDOG_POLL_MS)
                if (isReleased.get()) break
                if (isActiveAndAttached() && msSinceLastRender() >= FREEZE_WATCHDOG_MS) {
                    requestKeyFrameIfAllowed()
                }
            }
        }
    }

    private fun requestKeyFrameIfAllowed() {
        val now = System.currentTimeMillis()
        if (now - lastKeyFrameRequestTimeMs < FREEZE_WATCHDOG_MS) return
        lastKeyFrameRequestTimeMs = now
        Log.i(TAG, "Requesting fresh keyframe from Agent (freeze/surface recovery)")
        onKeyFrameNeeded?.invoke()
    }

    private fun feedCodecConfigLocked(codec: MediaCodec, csd0: ByteArray) {
        try {
            val inputIndex = codec.dequeueInputBuffer(5_000L)
            if (inputIndex >= 0) {
                val inputBuffer = codec.getInputBuffer(inputIndex)
                if (inputBuffer != null) {
                    inputBuffer.clear()
                    inputBuffer.put(csd0)
                    codec.queueInputBuffer(
                        inputIndex,
                        0,
                        csd0.size,
                        0L,
                        MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed feeding cached SPS/PPS on surface re-attach: ${e.message}")
        }
    }

    private fun tryStartCodecLocked() {
        val surface = currentSurface
        val config = currentConfig
        val csd0 = cachedCodecConfig
        if (mediaCodec != null || surface == null || !surface.isValid || config == null || csd0 == null) {
            return
        }

        try {
            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                config.width,
                config.height
            ).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }

            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, surface, null, 0)
            codec.start()
            awaitingKeyFrame = true
            lastPtsUs = -1L
            lastRenderedFrameTimeMs = System.currentTimeMillis()
            mediaCodec = codec
            drainJob = decoderScope.launch {
                drainOutputLoop(codec)
            }
            Log.i(TAG, "H264SurfaceDecoder started for ${config.width}x${config.height}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start MediaCodec decoder: ${e.message}", e)
            stopCodecLocked()
        }
    }

    private suspend fun drainOutputLoop(codec: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            while (coroutineContext.isActive && !isReleased.get()) {
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                if (outIndex >= 0) {
                    codec.releaseOutputBuffer(outIndex, true)
                    lastRenderedFrameTimeMs = System.currentTimeMillis()
                }
            }
        } catch (_: CancellationException) {
            // Normal shutdown
        } catch (e: Exception) {
            if (!isReleased.get()) {
                Log.w(TAG, "Decoder output drain loop stopped: ${e.message}")
            }
        }
    }

    private fun stopCodecLocked() {
        drainJob?.cancel()
        drainJob = null
        awaitingKeyFrame = true
        lastPtsUs = -1L
        val codec = mediaCodec
        mediaCodec = null
        if (codec != null) {
            try {
                codec.stop()
            } catch (_: Exception) {}
            try {
                codec.release()
            } catch (_: Exception) {}
        }
    }

    fun release() {
        if (!isReleased.compareAndSet(false, true)) return
        watchdogJob?.cancel()
        watchdogJob = null
        synchronized(codecLock) {
            stopCodecLocked()
            currentSurface = null
            currentConfig = null
            cachedCodecConfig = null
        }
        decoderScope.cancel()
        Log.i(TAG, "H264SurfaceDecoder released.")
    }
}
