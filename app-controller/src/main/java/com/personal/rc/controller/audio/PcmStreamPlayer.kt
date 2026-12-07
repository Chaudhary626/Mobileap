package com.personal.rc.controller.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency real-time AudioTrack playback for incoming 16-bit LE mono PCM microphone frames.
 */
class PcmStreamPlayer {

    companion object {
        private const val TAG = "PcmStreamPlayer"
        const val DEFAULT_SAMPLE_RATE_HZ = 16_000
    }

    private val lock = Any()
    private val isPlaying = AtomicBoolean(false)
    private var scope: CoroutineScope? = null
    private var frameChannel: Channel<ByteArray>? = null
    private var playJob: Job? = null
    private var audioTrack: AudioTrack? = null

    fun start(sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ) {
        synchronized(lock) {
            if (isPlaying.get()) return
            val safeRate = sampleRateHz.coerceIn(8_000, 48_000)
            val minBuf = AudioTrack.getMinBufferSize(
                safeRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBuf * 2, 4096)

            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(safeRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufferSize)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }

            val track = try {
                builder.build()
            } catch (e: Exception) {
                Log.e(TAG, "Failed building AudioTrack: ${e.message}", e)
                return
            }

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                Log.e(TAG, "AudioTrack failed to initialize (state=${track.state})")
                try { track.release() } catch (_: Exception) {}
                return
            }

            val channel = Channel<ByteArray>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            val playScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            audioTrack = track
            frameChannel = channel
            scope = playScope
            isPlaying.set(true)

            try {
                track.play()
            } catch (e: Exception) {
                Log.e(TAG, "AudioTrack.play failed: ${e.message}", e)
                stopLocked()
                return
            }

            playJob = playScope.launch {
                try {
                    for (pcm in channel) {
                        if (!isActive || !isPlaying.get()) break
                        track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                    }
                } catch (_: CancellationException) {
                    Log.d(TAG, "PcmStreamPlayer loop cancelled")
                } catch (e: Exception) {
                    Log.w(TAG, "PcmStreamPlayer write error: ${e.message}")
                }
            }
            Log.i(TAG, "PcmStreamPlayer started (${safeRate}Hz)")
        }
    }

    fun enqueue(pcmBytes: ByteArray) {
        if (!isPlaying.get() || pcmBytes.isEmpty()) return
        frameChannel?.trySend(pcmBytes)
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        val wasPlaying = isPlaying.getAndSet(false)
        frameChannel?.close()
        frameChannel = null
        playJob?.cancel()
        playJob = null
        scope = null

        val track = audioTrack
        audioTrack = null
        if (track != null) {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop()
                }
            } catch (_: Exception) {}
            try {
                track.release()
            } catch (_: Exception) {}
        }
        if (wasPlaying) {
            Log.i(TAG, "PcmStreamPlayer stopped")
        }
    }
}
