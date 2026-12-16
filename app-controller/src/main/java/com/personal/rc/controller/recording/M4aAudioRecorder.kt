package com.personal.rc.controller.recording

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Standalone AAC (.m4a) audio recorder using MediaCodec (audio/mp4a-latm, 16kHz mono, 64kbps)
 * and MediaMuxer (MUXER_OUTPUT_MPEG_4), writing directly into Music/RemoteControl/.
 */
class M4aAudioRecorder(
    private val context: Context,
    private val sampleRateHz: Int = 16_000
) {
    data class SavedAudioFile(
        val uri: Uri,
        val fileName: String
    )

    companion object {
        private const val TAG = "M4aAudioRecorder"
        private const val RELATIVE_MUSIC_DIR = "Music/RemoteControl"
        private const val BIT_RATE = 64_000

        fun defaultFileName(timestampMs: Long = System.currentTimeMillis()): String {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timestampMs))
            return "RC_Audio_$stamp.m4a"
        }
    }

    private data class PendingAacSample(
        val data: ByteArray,
        val ptsUs: Long,
        val flags: Int
    )

    private val lock = Any()
    private val outputFileName = defaultFileName()
    private var aacCodec: MediaCodec? = null
    private var codecFailed = false
    private var mediaMuxer: MediaMuxer? = null
    private var audioTrackIndex = -1
    private var muxerStarted = false

    private var firstPcmPtsUs = -1L
    private var lastSubmittedPtsUs = -1L
    private var lastWrittenAacPtsUs = -1L
    private var samplesWritten = 0L
    private var closed = false

    private val pendingSamples = ArrayList<PendingAacSample>()
    private var mediaStoreUri: Uri? = null
    private var parcelFd: ParcelFileDescriptor? = null
    private var legacyFile: File? = null

    fun getFileName(): String = outputFileName

    fun writePcm(timestampUs: Long, pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        synchronized(lock) {
            if (closed || codecFailed) return
            val codec = ensureCodecLocked() ?: return

            if (firstPcmPtsUs < 0L) {
                firstPcmPtsUs = timestampUs
            }
            var inputPtsUs = (timestampUs - firstPcmPtsUs).coerceAtLeast(0L)
            if (inputPtsUs <= lastSubmittedPtsUs) {
                inputPtsUs = lastSubmittedPtsUs + 1L
            }
            lastSubmittedPtsUs = inputPtsUs

            var offset = 0
            while (offset < pcmBytes.size && !closed) {
                val inputIndex = try {
                    codec.dequeueInputBuffer(10_000L)
                } catch (e: Exception) {
                    Log.w(TAG, "AAC dequeueInputBuffer failed: ${e.message}")
                    break
                }
                if (inputIndex < 0) {
                    drainCodecLocked(codec, endOfStream = false)
                    break
                }
                val inputBuf = codec.getInputBuffer(inputIndex) ?: break
                inputBuf.clear()
                val chunkLen = minOf(pcmBytes.size - offset, inputBuf.remaining())
                inputBuf.put(pcmBytes, offset, chunkLen)
                offset += chunkLen
                codec.queueInputBuffer(inputIndex, 0, chunkLen, inputPtsUs, 0)
                drainCodecLocked(codec, endOfStream = false)
            }
        }
    }

    fun stopAndSave(): SavedAudioFile? {
        synchronized(lock) {
            if (closed) {
                return mediaStoreUri?.let { SavedAudioFile(it, outputFileName) }
            }

            aacCodec?.let { codec ->
                try {
                    val idx = codec.dequeueInputBuffer(20_000L)
                    if (idx >= 0) {
                        val eosPts = (lastSubmittedPtsUs + 1L).coerceAtLeast(0L)
                        codec.queueInputBuffer(idx, 0, 0, eosPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                    drainCodecLocked(codec, endOfStream = true)
                } catch (_: Exception) {}
                try { codec.stop() } catch (_: Exception) {}
                try { codec.release() } catch (_: Exception) {}
            }
            aacCodec = null
            closed = true

            val muxer = mediaMuxer
            mediaMuxer = null
            if (muxer != null && muxerStarted && samplesWritten > 0L) {
                try {
                    muxer.stop()
                } catch (e: Exception) {
                    Log.w(TAG, "MediaMuxer.stop() failed: ${e.message}")
                }
            }
            try { muxer?.release() } catch (_: Exception) {}
            try { parcelFd?.close() } catch (_: Exception) {}
            parcelFd = null

            val uri = mediaStoreUri
            val outFile = legacyFile

            if (samplesWritten == 0L) {
                if (uri != null) {
                    try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                    mediaStoreUri = null
                }
                if (outFile != null && outFile.exists()) {
                    outFile.delete()
                }
                legacyFile = null
                return null
            }

            if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val publishValues = ContentValues().apply {
                        put(MediaStore.Audio.Media.IS_PENDING, 0)
                    }
                    context.contentResolver.update(uri, publishValues, null, null)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed clearing IS_PENDING for $uri: ${e.message}")
                }
                Log.i(TAG, "Saved M4A recording ($samplesWritten samples) -> $outputFileName ($uri)")
                return SavedAudioFile(uri, outputFileName)
            }

            if (outFile != null && outFile.exists()) {
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(outFile.absolutePath),
                    arrayOf("audio/mp4"),
                    null
                )
                val fileUri = Uri.fromFile(outFile)
                Log.i(TAG, "Saved legacy M4A recording ($samplesWritten samples) -> ${outFile.absolutePath}")
                return SavedAudioFile(fileUri, outputFileName)
            }

            return uri?.let { SavedAudioFile(it, outputFileName) }
        }
    }

    private fun ensureCodecLocked(): MediaCodec? {
        aacCodec?.let { return it }
        return try {
            val safeRate = sampleRateHz.coerceIn(8_000, 48_000)
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, safeRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            aacCodec = encoder
            encoder
        } catch (e: Exception) {
            Log.e(TAG, "Failed creating M4A AAC encoder: ${e.message}", e)
            codecFailed = true
            null
        }
    }

    private fun drainCodecLocked(codec: MediaCodec, endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        val timeoutUs = if (endOfStream) 10_000L else 0L
        var eosIterations = 0

        while (true) {
            val outIndex = try {
                codec.dequeueOutputBuffer(info, timeoutUs)
            } catch (e: Exception) {
                Log.w(TAG, "AAC dequeueOutputBuffer failed: ${e.message}")
                break
            }

            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream || ++eosIterations >= 5) break
                continue
            }
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxerStarted) {
                    startMuxerLocked(codec.outputFormat)
                }
                continue
            }
            if (outIndex >= 0) {
                try {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (outBuf != null && info.size > 0 && !isConfig) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        outBuf.get(bytes)

                        var ptsUs = info.presentationTimeUs.coerceAtLeast(0L)
                        if (ptsUs <= lastWrittenAacPtsUs) {
                            ptsUs = lastWrittenAacPtsUs + 1L
                        }
                        lastWrittenAacPtsUs = ptsUs

                        if (muxerStarted && audioTrackIndex >= 0) {
                            writeMuxedSampleLocked(bytes, ptsUs, info.flags)
                        } else if (pendingSamples.size < 200) {
                            pendingSamples.add(PendingAacSample(bytes, ptsUs, info.flags))
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(outIndex, false)
                }
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
    }

    private fun startMuxerLocked(outputFormat: MediaFormat): Boolean {
        return try {
            val muxer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, outputFileName)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                    put(MediaStore.Audio.Media.RELATIVE_PATH, RELATIVE_MUSIC_DIR)
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                mediaStoreUri = uri
                val pfd = resolver.openFileDescriptor(uri, "rw")
                    ?: run {
                        resolver.delete(uri, null, null)
                        mediaStoreUri = null
                        return false
                    }
                parcelFd = pfd
                MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                @Suppress("DEPRECATION")
                val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
                val targetDir = File(musicDir, "RemoteControl").apply { mkdirs() }
                val outFile = File(targetDir, outputFileName)
                legacyFile = outFile
                MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }

            audioTrackIndex = muxer.addTrack(outputFormat)
            muxer.start()
            mediaMuxer = muxer
            muxerStarted = true

            for (sample in pendingSamples) {
                writeMuxedSampleLocked(sample.data, sample.ptsUs, sample.flags)
            }
            pendingSamples.clear()
            Log.i(TAG, "M4aAudioRecorder muxer started -> $outputFileName")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed starting M4A MediaMuxer: ${e.message}", e)
            cleanupFailedInitLocked()
            false
        }
    }

    private fun writeMuxedSampleLocked(aacBytes: ByteArray, ptsUs: Long, flags: Int) {
        val cleanFlags = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()
        val info = MediaCodec.BufferInfo().apply {
            offset = 0
            size = aacBytes.size
            presentationTimeUs = ptsUs
            this.flags = cleanFlags
        }
        try {
            mediaMuxer?.writeSampleData(audioTrackIndex, ByteBuffer.wrap(aacBytes), info)
            samplesWritten++
        } catch (e: Exception) {
            Log.w(TAG, "M4A writeSampleData failed: ${e.message}")
        }
    }

    private fun cleanupFailedInitLocked() {
        try { mediaMuxer?.release() } catch (_: Exception) {}
        mediaMuxer = null
        muxerStarted = false
        audioTrackIndex = -1
        try { parcelFd?.close() } catch (_: Exception) {}
        parcelFd = null
        mediaStoreUri?.let { uri ->
            try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
        }
        mediaStoreUri = null
        legacyFile?.delete()
        legacyFile = null
        pendingSamples.clear()
    }
}
