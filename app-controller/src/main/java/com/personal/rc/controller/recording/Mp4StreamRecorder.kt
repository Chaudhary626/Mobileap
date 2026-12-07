package com.personal.rc.controller.recording

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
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
 * Streams incoming H.264 encoded packets ([8B ptsUs][1B flags][NAL bytes]) into a standard MP4 file
 * stored in public Movies/RemoteControl/ on the Controller device.
 */
class Mp4StreamRecorder(
    private val context: Context,
    private var width: Int,
    private var height: Int,
    private val displayNamePrefix: String = "RC"
) {
    companion object {
        private const val TAG = "Mp4StreamRecorder"
        private const val RELATIVE_MOVIES_DIR = "Movies/RemoteControl"
        private val json = Json { ignoreUnknownKeys = true }

        fun defaultFileName(prefix: String = "RC", timestampMs: Long = System.currentTimeMillis()): String {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timestampMs))
            return "${prefix}_$stamp.mp4"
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

    private val lock = Any()
    private var codecConfigBytes: ByteArray? = null
    private var mediaMuxer: MediaMuxer? = null
    private var videoTrackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private var awaitingKeyFrame: Boolean = true
    private var firstPtsUs: Long = -1L
    private var lastWrittenPtsUs: Long = -1L
    private var framesWritten: Long = 0L
    private var closed: Boolean = false

    private var mediaStoreUri: Uri? = null
    private var parcelFd: ParcelFileDescriptor? = null
    private var legacyFile: File? = null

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

    fun getFramesWritten(): Long = synchronized(lock) { framesWritten }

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
                return
            }

            if (!muxerStarted) {
                if (!isKeyFrame) {
                    return
                }
                if (!startMuxerLocked()) {
                    return
                }
            }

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
                Log.w(TAG, "writeSampleData failed: ${e.message}")
            }
        }
    }

    /**
     * Finalizes the MP4 container and makes it visible in Movies/RemoteControl/.
     * Deletes the pending MediaStore row or temp file if zero frames were written.
     */
    fun finalizeAndSave(): Uri? {
        synchronized(lock) {
            if (closed) return mediaStoreUri
            closed = true

            val muxer = mediaMuxer
            mediaMuxer = null

            if (muxer != null && muxerStarted && framesWritten > 0L) {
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

            if (framesWritten == 0L) {
                if (uri != null) {
                    try {
                        context.contentResolver.delete(uri, null, null)
                    } catch (_: Exception) {}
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
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    context.contentResolver.update(uri, publishValues, null, null)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed clearing IS_PENDING for $uri: ${e.message}")
                }
                Log.i(TAG, "Saved MP4 recording ($framesWritten frames) -> $uri")
                return uri
            }

            if (outFile != null && outFile.exists()) {
                MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf("video/mp4"), null)
                val fileUri = Uri.fromFile(outFile)
                Log.i(TAG, "Saved legacy MP4 recording ($framesWritten frames) -> ${outFile.absolutePath}")
                return fileUri
            }
            return uri
        }
    }

    private fun startMuxerLocked(): Boolean {
        val csd = codecConfigBytes ?: return false
        val safeW = (width.coerceAtLeast(16)) and 1.inv()
        val safeH = (height.coerceAtLeast(16)) and 1.inv()

        return try {
            val muxer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, defaultFileName(displayNamePrefix))
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, RELATIVE_MOVIES_DIR)
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val insertedUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return false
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
                val moviesRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
                val targetDir = File(moviesRoot, "RemoteControl").apply { mkdirs() }
                val outFile = File(targetDir, defaultFileName(displayNamePrefix))
                legacyFile = outFile
                MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, safeW, safeH)
            val (sps, pps) = splitAvcConfigNals(csd)
            if (sps != null && pps != null) {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            } else {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            }

            videoTrackIndex = muxer.addTrack(format)
            muxer.start()
            mediaMuxer = muxer
            muxerStarted = true
            Log.i(TAG, "MediaMuxer started (${safeW}x${safeH})")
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
