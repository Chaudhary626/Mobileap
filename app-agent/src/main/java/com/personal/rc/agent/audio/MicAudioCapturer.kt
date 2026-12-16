package com.personal.rc.agent.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.personal.rc.network.session.AuthenticatedSessionManager
import com.personal.rc.protocol.model.AudioFrameMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures 16-bit little-endian mono PCM microphone chunks (64 ms / 2048 bytes @ 16 kHz)
 * and forwards them to AuthenticatedSessionManager when AudioControlMessage(enabled = true) is active.
 */
class MicAudioCapturer(
    private val context: Context,
    private val session: AuthenticatedSessionManager,
    private val scope: CoroutineScope,
    private val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ
) {
    companion object {
        private const val TAG = "MicAudioCapturer"
        const val DEFAULT_SAMPLE_RATE_HZ = 16_000
        const val FRAME_BYTES = 2048 // 1024 samples * 2 bytes = 64 ms at 16 kHz
    }

    private val isRunning = AtomicBoolean(false)
    @Volatile
    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null

    @Volatile
    var lastErrorMessage: String? = null
        private set

    fun start(): Boolean {
        lastErrorMessage = null
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            lastErrorMessage = "RECORD_AUDIO permission not granted on Agent"
            Log.w(TAG, "Cannot start mic capture: $lastErrorMessage")
            return false
        }
        if (!isRunning.compareAndSet(false, true)) return true

        val safeRate = sampleRateHz.coerceIn(8_000, 48_000)
        val minBuf = AudioRecord.getMinBufferSize(
            safeRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            lastErrorMessage = "Unsupported AudioRecord configuration for ${safeRate}Hz"
            Log.e(TAG, lastErrorMessage!!)
            isRunning.set(false)
            return false
        }

        val bufferSize = maxOf(minBuf * 2, FRAME_BYTES * 4)
        val recorder = createRecorder(safeRate, bufferSize)
        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            lastErrorMessage = "AudioRecord initialization failed (microphone busy or unavailable)"
            Log.e(TAG, lastErrorMessage!!)
            try { recorder?.release() } catch (_: Exception) {}
            isRunning.set(false)
            return false
        }

        audioRecord = recorder
        try {
            recorder.startRecording()
        } catch (e: Exception) {
            lastErrorMessage = "AudioRecord.startRecording failed: ${e.message}"
            Log.e(TAG, lastErrorMessage!!, e)
            stop()
            return false
        }

        captureJob = scope.launch(Dispatchers.IO) {
            val frameBuf = ByteArray(FRAME_BYTES)
            try {
                while (isActive && isRunning.get() && session.isEstablished) {
                    var offset = 0
                    while (offset < FRAME_BYTES && isActive && isRunning.get()) {
                        val read = recorder.read(frameBuf, offset, FRAME_BYTES - offset)
                        if (read > 0) {
                            offset += read
                        } else if (read < 0) {
                            Log.w(TAG, "AudioRecord.read returned error code $read")
                            break
                        }
                    }
                    if (offset == FRAME_BYTES && isRunning.get() && session.isEstablished) {
                        val msg = AudioFrameMessage(
                            timestampUs = System.nanoTime() / 1_000L,
                            pcmBytes = frameBuf.copyOf()
                        )
                        session.trySendAudioFrame(msg.encodeToBinary())
                    }
                }
            } catch (_: CancellationException) {
                Log.i(TAG, "Mic capture loop cancelled")
            } catch (e: Exception) {
                if (isRunning.get()) {
                    Log.w(TAG, "Mic capture loop stopped with error: ${e.message}")
                }
            } finally {
                stop()
            }
        }
        Log.i(TAG, "MicAudioCapturer started (${safeRate}Hz, mono PCM 16-bit)")
        return true
    }

    @Suppress("MissingPermission")
    private fun createRecorder(sampleRate: Int, bufferSize: Int): AudioRecord? {
        // VOICE_RECOGNITION permits concurrent microphone capture alongside MediaProjection on Android 10+
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            try {
                val rec = AudioRecord(
                    source,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord source $source init failed: ${e.message}")
            }
        }
        return null
    }

    fun stop() {
        val wasRunning = isRunning.getAndSet(false)
        captureJob?.cancel()
        captureJob = null

        val recorder = audioRecord
        audioRecord = null
        if (recorder != null) {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (_: Exception) {}
            try {
                recorder.release()
            } catch (_: Exception) {}
        }
        if (wasRunning) {
            Log.i(TAG, "MicAudioCapturer stopped cleanly")
        }
    }
}
