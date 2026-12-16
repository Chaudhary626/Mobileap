package com.personal.rc.agent.screen

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import com.personal.rc.protocol.model.ScreenConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * Captures the device screen via MediaProjection + VirtualDisplay and streams hardware-encoded
 * H.264 NAL frames to the active EncodedFrameSink (Live session or in-memory VPS Vault).
 */
class ScreenStreamEncoder(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    @Volatile private var currentSink: EncodedFrameSink,
    private val scope: CoroutineScope,
    private val maxFps: Int = 10,
    private val bitrateBps: Int = 320_000,
    private val scale: Float = 0.32f
) {
    companion object {
        private const val TAG = "ScreenStreamEncoder"
        const val FLAG_KEY_FRAME: Byte = 0x01
        const val FLAG_CODEC_CONFIG: Byte = 0x02
        const val FRAME_HEADER_SIZE_BYTES = 9 // 8-byte presentationTimeUs + 1-byte flags
        private const val SYNC_FRAME_INTERVAL_MS = 2_000L
        private const val REPEAT_PREVIOUS_FRAME_AFTER_US = 100_000L
    }

    private val isRunning = AtomicBoolean(false)
    private var mediaCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var drainJob: Job? = null
    private var syncFrameJob: Job? = null
    private var cachedCodecConfigPayload: ByteArray? = null
    private var lastConfig: ScreenConfig? = null

    fun currentSinkRef(): EncodedFrameSink = currentSink

    fun requestKeyFrame() {
        if (!isRunning.get()) return
        val sink = currentSink
        scope.launch(Dispatchers.IO) {
            try {
                if (sink.isActive) {
                    lastConfig?.let { sink.onConfig(it) }
                    cachedCodecConfigPayload?.let { sink.onCodecConfigPacket(it) }
                }
                mediaCodec?.setParameters(Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                })
                Log.d(TAG, "Triggered on-demand IDR keyframe + SPS/PPS refresh")
            } catch (e: Exception) {
                Log.w(TAG, "Failed requesting keyframe: ${e.message}")
            }
        }
    }

    fun switchSink(newSink: EncodedFrameSink) {
        val oldSink = currentSink
        currentSink = newSink
        scope.launch(Dispatchers.IO) {
            try {
                lastConfig?.let { newSink.onConfig(it) }
                cachedCodecConfigPayload?.let { newSink.onCodecConfigPacket(it) }
                mediaCodec?.setParameters(Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                })
            } catch (e: Exception) {
                Log.w(TAG, "Error priming switched sink: ${e.message}")
            } finally {
                if (oldSink !== newSink) {
                    oldSink.close()
                }
            }
        }
        Log.i(TAG, "Hot-swapped encoder sink -> ${newSink::class.simpleName}")
    }

    suspend fun start() {
        if (!isRunning.compareAndSet(false, true)) return

        try {
            val (rawWidth, rawHeight, dpi, orientation) = queryDisplayInfo()
            val clampedScale = scale.coerceIn(0.1f, 1.0f)
            val scaledWidth = ((rawWidth * clampedScale).toInt().coerceIn(240, 3840)) and 1.inv()
            val scaledHeight = ((rawHeight * clampedScale).toInt().coerceIn(240, 3840)) and 1.inv()
            val safeFps = maxFps.coerceIn(1, 60)
            val safeBitrate = bitrateBps.coerceIn(100_000, 20_000_000)

            val (codec, actualWidth, actualHeight) = configureEncoderWithFallbacks(
                targetWidth = scaledWidth,
                targetHeight = scaledHeight,
                fps = safeFps,
                bitrate = safeBitrate
            )
            mediaCodec = codec

            val config = ScreenConfig(
                width = actualWidth,
                height = actualHeight,
                dpi = dpi,
                orientation = orientation
            )
            lastConfig = config
            currentSink.onConfig(config)
            Log.i(TAG, "Sent ScreenConfig: ${actualWidth}x${actualHeight}, dpi=$dpi, fps=$safeFps, bitrate=$safeBitrate")

            val surface = codec.createInputSurface()
            inputSurface = surface
            codec.start()

            virtualDisplay = mediaProjection.createVirtualDisplay(
                "RC-ScreenCapture",
                actualWidth,
                actualHeight,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )

            drainJob = scope.launch(Dispatchers.IO) {
                drainEncoderLoop(codec)
            }
            syncFrameJob = scope.launch(Dispatchers.IO) {
                while (isActive && isRunning.get()) {
                    delay(SYNC_FRAME_INTERVAL_MS)
                    if (!isActive || !isRunning.get()) break
                    if (!currentSink.isActive) continue
                    try {
                        codec.setParameters(Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                        })
                    } catch (_: Exception) {}
                }
            }
            Log.i(TAG, "ScreenStreamEncoder started successfully.")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start ScreenStreamEncoder: ${e.message}", e)
            stop()
            throw e
        }
    }

    private suspend fun drainEncoderLoop(codec: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            while (coroutineContext.isActive && isRunning.get()) {
                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                if (outputIndex >= 0) {
                    try {
                        if (bufferInfo.size > 0) {
                            val outputBuffer = codec.getOutputBuffer(outputIndex)
                            if (outputBuffer != null) {
                                outputBuffer.position(bufferInfo.offset)
                                outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                val nalBytes = ByteArray(bufferInfo.size)
                                outputBuffer.get(nalBytes)

                                val isKeyFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val packedPayload = packFramePayload(
                                    presentationTimeUs = bufferInfo.presentationTimeUs,
                                    isKeyFrame = isKeyFrame,
                                    isCodecConfig = isCodecConfig,
                                    nalBytes = nalBytes
                                )

                                val sink = currentSink
                                if (isCodecConfig) {
                                    cachedCodecConfigPayload = packedPayload
                                    if (sink.isActive) {
                                        sink.onCodecConfigPacket(packedPayload)
                                        Log.d(TAG, "Sent H.264 codec config frame (${nalBytes.size} bytes)")
                                    }
                                } else if (sink.isActive) {
                                    sink.onVideoFramePacket(
                                        packet = packedPayload,
                                        isKeyFrame = isKeyFrame,
                                        cachedCodecConfig = cachedCodecConfigPayload
                                    )
                                }
                            }
                        }
                    } finally {
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                }
            }
        } catch (_: CancellationException) {
            Log.i(TAG, "Encoder drain loop cancelled.")
        } catch (e: Exception) {
            if (isRunning.get()) {
                Log.w(TAG, "Encoder drain loop stopped with error: ${e.message}")
            }
        } finally {
            stop()
        }
    }

    private fun packFramePayload(
        presentationTimeUs: Long,
        isKeyFrame: Boolean,
        isCodecConfig: Boolean,
        nalBytes: ByteArray
    ): ByteArray {
        var flags = 0
        if (isKeyFrame) flags = flags or FLAG_KEY_FRAME.toInt()
        if (isCodecConfig) flags = flags or FLAG_CODEC_CONFIG.toInt()

        return ByteBuffer.allocate(FRAME_HEADER_SIZE_BYTES + nalBytes.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putLong(presentationTimeUs)
            .put(flags.toByte())
            .put(nalBytes)
            .array()
    }

    private data class DisplayInfo(
        val width: Int,
        val height: Int,
        val dpi: Int,
        val orientation: Int
    )

    private fun queryDisplayInfo(): DisplayInfo {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        var width: Int
        var height: Int

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            width = bounds.width()
            height = bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            width = metrics.widthPixels
            height = metrics.heightPixels
        }

        val resMetrics = context.resources.displayMetrics
        if (width <= 0 || height <= 0) {
            width = resMetrics.widthPixels.coerceAtLeast(240)
            height = resMetrics.heightPixels.coerceAtLeast(240)
        }
        val dpi = resMetrics.densityDpi.coerceIn(100, 800)
        val orientation = context.resources.configuration.orientation
        return DisplayInfo(width = width, height = height, dpi = dpi, orientation = orientation)
    }

    private data class ConfiguredCodec(
        val codec: MediaCodec,
        val width: Int,
        val height: Int
    )

    private fun configureEncoderWithFallbacks(
        targetWidth: Int,
        targetHeight: Int,
        fps: Int,
        bitrate: Int
    ): ConfiguredCodec {
        val alignedW = (targetWidth and 15.inv()).coerceAtLeast(240)
        val alignedH = (targetHeight and 15.inv()).coerceAtLeast(240)
        val stdW = if (targetWidth > targetHeight) 640 else 368
        val stdH = if (targetWidth > targetHeight) 368 else 640

        data class ProfileAttempt(
            val label: String,
            val w: Int,
            val h: Int,
            val bitrateMode: Int?,
            val includeRepeatAndNoBFrames: Boolean
        )

        val attempts = listOf(
            ProfileAttempt("CBR_low_latency", targetWidth, targetHeight, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, true),
            ProfileAttempt("VBR_16aligned", alignedW, alignedH, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, false),
            ProfileAttempt("Standard_safe", stdW, stdH, null, false)
        )

        var lastError: Exception? = null
        for (attempt in attempts) {
            var candidate: MediaCodec? = null
            try {
                candidate = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, attempt.w, attempt.h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    if (attempt.bitrateMode != null) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, attempt.bitrateMode)
                    }
                    if (attempt.includeRepeatAndNoBFrames) {
                        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_PREVIOUS_FRAME_AFTER_US)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        }
                    }
                }
                candidate.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return ConfiguredCodec(candidate, attempt.w, attempt.h)
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Encoder profile ${attempt.label} (${attempt.w}x${attempt.h}) failed: ${e.message}")
                try { candidate?.release() } catch (_: Exception) {}
            }
        }
        throw lastError ?: IllegalStateException("All H.264 encoder configurations failed")
    }

    fun stop() {
        val wasRunning = isRunning.getAndSet(false)
        if (!wasRunning && mediaCodec == null && virtualDisplay == null && inputSurface == null) {
            return
        }

        drainJob?.cancel()
        drainJob = null
        syncFrameJob?.cancel()
        syncFrameJob = null

        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing VirtualDisplay: ${e.message}")
        }
        virtualDisplay = null

        try {
            mediaCodec?.stop()
        } catch (_: Exception) {}
        try {
            mediaCodec?.release()
        } catch (_: Exception) {}
        mediaCodec = null

        try {
            inputSurface?.release()
        } catch (_: Exception) {}
        inputSurface = null

        cachedCodecConfigPayload = null
        lastConfig = null
        currentSink.close()
        Log.i(TAG, "ScreenStreamEncoder stopped (MediaProjection preserved).")
    }
}
