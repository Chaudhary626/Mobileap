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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * Hardware-accelerated H.264 MediaCodec decoder bound to a SurfaceView's Surface.
 */
class H264SurfaceDecoder {

    companion object {
        private const val TAG = "H264SurfaceDecoder"
        const val FLAG_KEY_FRAME: Byte = 0x01
        const val FLAG_CODEC_CONFIG: Byte = 0x02
        const val FRAME_HEADER_SIZE_BYTES = 9 // 8-byte presentationTimeUs + 1-byte flags
        private const val FRAME_GAP_THRESHOLD_US = 300_000L
    }

    private val codecLock = Any()
    private val decoderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val isReleased = AtomicBoolean(false)

    private var mediaCodec: MediaCodec? = null
    private var currentSurface: Surface? = null
    private var currentConfig: ScreenConfig? = null
    private var cachedCodecConfig: ByteArray? = null
    private var drainJob: Job? = null
    private var awaitingKeyFrame: Boolean = true
    private var lastPtsUs: Long = -1L

    fun attachSurface(surface: Surface) {
        synchronized<Unit>(codecLock) {
            if (isReleased.get()) return
            currentSurface = surface
            tryStartCodecLocked()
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
