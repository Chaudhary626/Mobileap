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
import com.personal.rc.controller.video.H264SurfaceDecoder
import com.personal.rc.network.vault.VaultChunkDecryptor
import com.personal.rc.network.vault.VaultCrypto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Streams incoming H.264 encoded video packets and optional 16-bit LE mono PCM audio frames
 * into a standard MP4 (Movies/RemoteControl/) or standalone AAC M4A (Music/RemoteControl/).
 */
class Mp4StreamRecorder(
    private val context: Context,
    private var width: Int,
    private var height: Int,
    private val displayNamePrefix: String = "RC",
    private val expectAudio: Boolean = false,
    private val audioSampleRateHz: Int = 16_000
) {
    companion object {
        private const val TAG = "Mp4StreamRecorder"
        private const val RELATIVE_MOVIES_DIR = "Movies/RemoteControl"
        private const val RELATIVE_MUSIC_DIR = "Music/RemoteControl"
        private const val AUDIO_WAIT_TIMEOUT_MS = 1_500L
        private const val MAX_BUFFERED_VIDEO_FRAMES = 45
        private const val MAX_BUFFERED_AUDIO_FRAMES = 240
        private val json = Json { ignoreUnknownKeys = true }

        fun defaultFileName(
            prefix: String = "RC",
            extension: String = "mp4",
            timestampMs: Long = System.currentTimeMillis()
        ): String {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timestampMs))
            return "${prefix}_$stamp.$extension"
        }

        /**
         * Decrypts an encrypted ".rcvault" stream in memory and remuxes its frames directly to an MP4
         * inside Movies/RemoteControl/. Stops gracefully at truncated EOF so battery-drop tails recover cleanly.
         */
        fun remuxFromVaultStream(
            context: Context,
            initialWidth: Int,
            initialHeight: Int,
            decryptor: VaultChunkDecryptor,
            input: InputStream,
            fileNamePrefix: String = "RC_VAULT"
        ): Boolean {
            val safeWidth = (initialWidth.coerceAtLeast(16)) and 1.inv()
            val safeHeight = (initialHeight.coerceAtLeast(16)) and 1.inv()
            val recorder = Mp4StreamRecorder(
                context = context,
                width = safeWidth,
                height = safeHeight,
                displayNamePrefix = fileNamePrefix
            )

            var framesProcessed = 0L
            return try {
                while (true) {
                    val chunk = decryptor.readNextChunk(input) ?: break
                    when (chunk.chunkType) {
                        VaultCrypto.CHUNK_CONFIG -> {
                            val text = String(chunk.payload, Charsets.UTF_8)
                            try {
                                val obj = json.parseToJsonElement(text).jsonObject
                                val w = obj["width"]?.jsonPrimitive?.intOrNull
                                val h = obj["height"]?.jsonPrimitive?.intOrNull
                                if (w != null && h != null && w > 0 && h > 0) {
                                    recorder.updateDimensions(w, h)
                                }
                            } catch (_: Exception) {
                                // Ignore malformed metadata chunk and rely on header dimensions
                            }
                        }
                        VaultCrypto.CHUNK_FRAME -> {
                            recorder.writeEncodedPacket(chunk.payload)
                            framesProcessed++
                        }
                    }
                }
                val saved = recorder.finalizeAndSave()
                saved != null && framesProcessed > 0L
            } catch (e: Exception) {
                Log.w(TAG, "Vault remux failed cleanly after $framesProcessed chunks: ${e.message}")
                recorder.finalizeAndSave()
                false
            }
        }
    }

    private data class BufferedVideoSample(
        val data: ByteArray,
        val rawPtsUs: Long,
        val isKeyFrame: Boolean
    )

    private data class BufferedAudioSample(
        val data: ByteArray,
        val ptsUs: Long,
        val flags: Int
    )

    private val lock = Any()
    private val createdAtMs = System.currentTimeMillis()
    private var codecConfigBytes: ByteArray? = null
    private var mediaMuxer: MediaMuxer? = null
    private var videoTrackIndex: Int = -1
    private var audioTrackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private var audioOnlyFile: Boolean = false
    private var awaitingKeyFrame: Boolean = true

    private var firstPtsUs: Long = -1L
    private var lastWrittenPtsUs: Long = -1L
    private var framesWritten: Long = 0L

    private var aacCodec: MediaCodec? = null
    private var aacCodecFailed: Boolean = false
    private var audioOutputFormat: MediaFormat? = null
    private var firstAudioPtsUs: Long = -1L
    private var lastWrittenAudioPtsUs: Long = -1L
    private var audioFramesWritten: Long = 0L

    private val pendingVideoSamples = ArrayList<BufferedVideoSample>()
    private val pendingAudioSamples = ArrayList<BufferedAudioSample>()
    private var closed: Boolean = false

    private var mediaStoreUri: Uri? = null
    private var parcelFd: ParcelFileDescriptor? = null
    private var legacyFile: File? = null

    fun isAudioOnly(): Boolean = synchronized(lock) { audioOnlyFile }

    fun updateDimensions(newWidth: Int, newHeight: Int) {
        synchronized(lock) {
            if (closed) return
            val evenW = (newWidth.coerceAtLeast(16)) and 1.inv()
            val evenH = (newHeight.coerceAtLeast(16)) and 1.inv()
            if (evenW == width && evenH == height) return
            width = evenW
            height = evenH
        }
    }

    fun getFramesWritten(): Long = synchronized(lock) { framesWritten + audioFramesWritten }

    fun writeEncodedPacket(rawPacket: ByteArray) {
        if (rawPacket.size <= H264SurfaceDecoder.FRAME_HEADER_SIZE_BYTES) return

        val headerBuf = ByteBuffer.wrap(rawPacket, 0, H264SurfaceDecoder.FRAME_HEADER_SIZE_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
        val rawPtsUs = headerBuf.long
        val flags = headerBuf.get()
        val nalBytes = rawPacket.copyOfRange(H264SurfaceDecoder.FRAME_HEADER_SIZE_BYTES, rawPacket.size)

        val isCodecConfig = (flags.toInt() and H264SurfaceDecoder.FLAG_CODEC_CONFIG.toInt()) != 0
        val isKeyFrame = (flags.toInt() and H264SurfaceDecoder.FLAG_KEY_FRAME.toInt()) != 0

        synchronized(lock) {
            if (closed) return

            if (isCodecConfig) {
                codecConfigBytes = nalBytes
                tryStartMuxerLocked()
                return
            }

            if (!muxerStarted) {
                if (pendingVideoSamples.isEmpty() && !isKeyFrame) {
                    return
                }
                if (pendingVideoSamples.size < MAX_BUFFERED_VIDEO_FRAMES) {
                    pendingVideoSamples.add(BufferedVideoSample(nalBytes, rawPtsUs, isKeyFrame))
                }
                tryStartMuxerLocked()
                return
            }

            if (videoTrackIndex < 0) {
                return
            }
            writeVideoSampleLocked(nalBytes, rawPtsUs, isKeyFrame)
        }
    }

    fun writeAudioPcm(timestampUs: Long, pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        synchronized(lock) {
            if (closed || aacCodecFailed) return
            if (muxerStarted && audioTrackIndex < 0) {
                // Muxer already started video-only (e.g. audio arrived after timeout)
                return
            }

            val codec = ensureAacCodecLocked() ?: return
            if (firstAudioPtsUs < 0L) {
                firstAudioPtsUs = timestampUs
            }
            var inputPtsUs = (timestampUs - firstAudioPtsUs).coerceAtLeast(0L)
            if (inputPtsUs <= lastWrittenAudioPtsUs) {
                inputPtsUs = lastWrittenAudioPtsUs + 1L
            }

            var offset = 0
            while (offset < pcmBytes.size && !closed) {
                val inputIndex = try {
                    codec.dequeueInputBuffer(0L)
                } catch (e: Exception) {
                    Log.w(TAG, "AAC dequeueInputBuffer failed: ${e.message}")
                    break
                }
                if (inputIndex < 0) {
                    drainAacCodecLocked(codec, endOfStream = false)
                    break
                }
                val inputBuf = codec.getInputBuffer(inputIndex) ?: break
                inputBuf.clear()
                val chunkLen = minOf(pcmBytes.size - offset, inputBuf.remaining())
                inputBuf.put(pcmBytes, offset, chunkLen)
                offset += chunkLen
                codec.queueInputBuffer(inputIndex, 0, chunkLen, inputPtsUs, 0)
                drainAacCodecLocked(codec, endOfStream = false)
            }

            if (!muxerStarted) {
                tryStartMuxerLocked()
            }
        }
    }

    /**
     * Finalizes the MP4/M4A container and publishes it in Movies/RemoteControl/ or Music/RemoteControl/.
     * Deletes the pending MediaStore row or temp file if zero frames were written.
     */
    fun finalizeAndSave(): Uri? {
        synchronized(lock) {
            if (closed) return mediaStoreUri

            aacCodec?.let { codec ->
                try {
                    val idx = codec.dequeueInputBuffer(20_000L)
                    if (idx >= 0) {
                        val pts = (lastWrittenAudioPtsUs + 1L).coerceAtLeast(0L)
                        codec.queueInputBuffer(idx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                    drainAacCodecLocked(codec, endOfStream = true)
                } catch (_: Exception) {}
                try { codec.stop() } catch (_: Exception) {}
                try { codec.release() } catch (_: Exception) {}
            }
            aacCodec = null

            if (!muxerStarted) {
                tryStartMuxerLocked(fromFinalize = true)
            }

            closed = true

            val muxer = mediaMuxer
            mediaMuxer = null
            val totalWritten = framesWritten + audioFramesWritten

            if (muxer != null && muxerStarted && totalWritten > 0L) {
                try {
                    muxer.stop()
                } catch (e: Exception) {
                    Log.w(TAG, "MediaMuxer.stop() failed: ${e.message}")
                }
            }
            try {
                muxer?.release()
            } catch (_: Exception) {}

            try {
                parcelFd?.close()
            } catch (_: Exception) {}
            parcelFd = null

            val uri = mediaStoreUri
            val outFile = legacyFile

            if (totalWritten == 0L) {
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
                        if (audioOnlyFile) {
                            put(MediaStore.Audio.Media.IS_PENDING, 0)
                        } else {
                            put(MediaStore.Video.Media.IS_PENDING, 0)
                        }
                    }
                    context.contentResolver.update(uri, publishValues, null, null)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed clearing IS_PENDING for $uri: ${e.message}")
                }
                Log.i(TAG, "Saved recording (video=$framesWritten, audio=$audioFramesWritten) -> $uri")
                return uri
            }

            if (outFile != null && outFile.exists()) {
                val mime = if (audioOnlyFile) "audio/mp4" else "video/mp4"
                MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf(mime), null)
                val fileUri = Uri.fromFile(outFile)
                Log.i(TAG, "Saved legacy recording -> ${outFile.absolutePath}")
                return fileUri
            }
            return uri
        }
    }

    private fun tryStartMuxerLocked(fromFinalize: Boolean = false) {
        if (muxerStarted) return
        val hasVideoReady = codecConfigBytes != null && pendingVideoSamples.any { it.isKeyFrame }
        val hasAudioReady = audioOutputFormat != null
        val elapsedMs = System.currentTimeMillis() - createdAtMs

        when {
            !expectAudio -> {
                if (hasVideoReady) {
                    startMuxerLocked(includeVideo = true, includeAudio = false)
                }
            }
            hasVideoReady && hasAudioReady -> {
                startMuxerLocked(includeVideo = true, includeAudio = true)
            }
            hasVideoReady && (elapsedMs >= AUDIO_WAIT_TIMEOUT_MS || pendingVideoSamples.size >= MAX_BUFFERED_VIDEO_FRAMES || fromFinalize) -> {
                startMuxerLocked(includeVideo = true, includeAudio = false)
            }
            !hasVideoReady && hasAudioReady && (elapsedMs >= AUDIO_WAIT_TIMEOUT_MS || fromFinalize) -> {
                startMuxerLocked(includeVideo = false, includeAudio = true)
            }
        }
    }

    private fun ensureAacCodecLocked(): MediaCodec? {
        aacCodec?.let { return it }
        return try {
            val safeRate = audioSampleRateHz.coerceIn(8_000, 48_000)
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, safeRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            aacCodec = encoder
            encoder
        } catch (e: Exception) {
            Log.e(TAG, "Failed creating AAC encoder: ${e.message}", e)
            aacCodecFailed = true
            null
        }
    }

    private fun drainAacCodecLocked(codec: MediaCodec, endOfStream: Boolean) {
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
                audioOutputFormat = codec.outputFormat
                Log.i(TAG, "AAC encoder output format ready: $audioOutputFormat")
                if (!muxerStarted) {
                    tryStartMuxerLocked()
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
                        val aacBytes = ByteArray(info.size)
                        outBuf.get(aacBytes)

                        var ptsUs = info.presentationTimeUs.coerceAtLeast(0L)
                        if (ptsUs <= lastWrittenAudioPtsUs) {
                            ptsUs = lastWrittenAudioPtsUs + 1L
                        }
                        lastWrittenAudioPtsUs = ptsUs

                        if (muxerStarted && audioTrackIndex >= 0) {
                            writeAudioSampleLocked(aacBytes, ptsUs, info.flags)
                        } else if (!muxerStarted && pendingAudioSamples.size < MAX_BUFFERED_AUDIO_FRAMES) {
                            pendingAudioSamples.add(BufferedAudioSample(aacBytes, ptsUs, info.flags))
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

    private fun writeVideoSampleLocked(nalBytes: ByteArray, rawPtsUs: Long, isKeyFrame: Boolean) {
        if (awaitingKeyFrame) {
            if (!isKeyFrame) return
            awaitingKeyFrame = false
        }

        if (firstPtsUs < 0L) {
            firstPtsUs = rawPtsUs
        }
        var adjustedPtsUs = (rawPtsUs - firstPtsUs).coerceAtLeast(0L)
        if (adjustedPtsUs <= lastWrittenPtsUs) {
            adjustedPtsUs = lastWrittenPtsUs + 1L
        }
        lastWrittenPtsUs = adjustedPtsUs

        val bufferInfo = MediaCodec.BufferInfo().apply {
            offset = 0
            size = nalBytes.size
            presentationTimeUs = adjustedPtsUs
            this.flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        }

        try {
            mediaMuxer?.writeSampleData(videoTrackIndex, ByteBuffer.wrap(nalBytes), bufferInfo)
            framesWritten++
        } catch (e: Exception) {
            Log.w(TAG, "Video writeSampleData failed: ${e.message}")
        }
    }

    private fun writeAudioSampleLocked(aacBytes: ByteArray, ptsUs: Long, flags: Int) {
        val cleanFlags = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()
        val bufferInfo = MediaCodec.BufferInfo().apply {
            offset = 0
            size = aacBytes.size
            presentationTimeUs = ptsUs
            this.flags = cleanFlags
        }
        try {
            mediaMuxer?.writeSampleData(audioTrackIndex, ByteBuffer.wrap(aacBytes), bufferInfo)
            audioFramesWritten++
        } catch (e: Exception) {
            Log.w(TAG, "Audio writeSampleData failed: ${e.message}")
        }
    }

    private fun startMuxerLocked(includeVideo: Boolean, includeAudio: Boolean): Boolean {
        val csd = if (includeVideo) codecConfigBytes ?: return false else null
        val audioFmt = if (includeAudio) audioOutputFormat ?: return false else null
        val isAudioStandalone = !includeVideo && includeAudio
        audioOnlyFile = isAudioStandalone

        val safeW = (width.coerceAtLeast(16)) and 1.inv()
        val safeH = (height.coerceAtLeast(16)) and 1.inv()

        return try {
            val ext = if (isAudioStandalone) "m4a" else "mp4"
            val namePrefix = if (isAudioStandalone && displayNamePrefix == "RC") "RC_AUDIO" else displayNamePrefix
            val fileName = defaultFileName(namePrefix, ext)

            val muxer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    if (isAudioStandalone) {
                        put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                        put(MediaStore.Audio.Media.RELATIVE_PATH, RELATIVE_MUSIC_DIR)
                        put(MediaStore.Audio.Media.IS_PENDING, 1)
                    } else {
                        put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(MediaStore.Video.Media.RELATIVE_PATH, RELATIVE_MOVIES_DIR)
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    }
                }
                val resolver = context.contentResolver
                val collectionUri = if (isAudioStandalone) {
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                }
                val insertedUri = resolver.insert(collectionUri, values) ?: return false
                mediaStoreUri = insertedUri
                val pfd = resolver.openFileDescriptor(insertedUri, "rw")
                    ?: run {
                        resolver.delete(insertedUri, null, null)
                        mediaStoreUri = null
                        return false
                    }
                parcelFd = pfd
                MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                @Suppress("DEPRECATION")
                val baseDir = Environment.getExternalStoragePublicDirectory(
                    if (isAudioStandalone) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
                )
                val targetDir = File(baseDir, "RemoteControl").apply { mkdirs() }
                val outFile = File(targetDir, fileName)
                legacyFile = outFile
                MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }

            if (csd != null) {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, safeW, safeH)
                val (sps, pps) = splitAvcConfigNals(csd)
                if (sps != null && pps != null) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                    format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                } else {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                }
                videoTrackIndex = muxer.addTrack(format)
            }

            if (audioFmt != null) {
                audioTrackIndex = muxer.addTrack(audioFmt)
            }

            muxer.start()
            mediaMuxer = muxer
            muxerStarted = true
            Log.i(TAG, "MediaMuxer started (video=$includeVideo, audio=$includeAudio, standalone=$isAudioStandalone)")

            if (includeVideo) {
                for (sample in pendingVideoSamples) {
                    writeVideoSampleLocked(sample.data, sample.rawPtsUs, sample.isKeyFrame)
                }
            }
            pendingVideoSamples.clear()

            if (includeAudio) {
                for (sample in pendingAudioSamples) {
                    writeAudioSampleLocked(sample.data, sample.ptsUs, sample.flags)
                }
            }
            pendingAudioSamples.clear()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed starting MediaMuxer: ${e.message}", e)
            cleanupFailedInitLocked()
            false
        }
    }

    private fun cleanupFailedInitLocked() {
        try {
            mediaMuxer?.release()
        } catch (_: Exception) {}
        mediaMuxer = null
        muxerStarted = false
        videoTrackIndex = -1
        audioTrackIndex = -1
        try {
            parcelFd?.close()
        } catch (_: Exception) {}
        parcelFd = null
        mediaStoreUri?.let { uri ->
            try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
        }
        mediaStoreUri = null
        legacyFile?.delete()
        legacyFile = null
        pendingVideoSamples.clear()
        pendingAudioSamples.clear()
    }

    private fun splitAvcConfigNals(configBytes: ByteArray): Pair<ByteArray?, ByteArray?> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i <= configBytes.size - 4) {
            if (configBytes[i] == 0.toByte() &&
                configBytes[i + 1] == 0.toByte() &&
                configBytes[i + 2] == 0.toByte() &&
                configBytes[i + 3] == 1.toByte()
            ) {
                starts.add(i)
                i += 4
            } else if (i <= configBytes.size - 3 &&
                configBytes[i] == 0.toByte() &&
                configBytes[i + 1] == 0.toByte() &&
                configBytes[i + 2] == 1.toByte()
            ) {
                starts.add(i)
                i += 3
            } else {
                i++
            }
        }
        if (starts.isEmpty()) return null to null

        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (idx in starts.indices) {
            val start = starts[idx]
            val end = if (idx + 1 < starts.size) starts[idx + 1] else configBytes.size
            val scLen = if (start + 3 < configBytes.size && configBytes[start + 2] == 0.toByte()) 4 else 3
            if (start + scLen < end) {
                val nalType = configBytes[start + scLen].toInt() and 0x1F
                val nal = configBytes.copyOfRange(start, end)
                if (nalType == 7) sps = nal
                if (nalType == 8) pps = nal
            }
        }
        return sps to pps
    }
}
