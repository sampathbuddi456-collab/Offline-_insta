package com.local.reelcache

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.webkit.CookieManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

object ReelCacheManager {

    private const val PREFS_NAME = "reel_cache_prefs"
    private const val KEY_DATA_SAVER = "data_saver_enabled"
    private const val MAX_CACHE_BYTES = 1024L * 1024L * 1024L // 1 GB limit
    private const val MIN_VIDEO_BYTES = 250_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Boolean>()
    private val downloadSemaphore = Semaphore(2)
    private val muxLock = Any()

    private data class PendingTrack(
        val id: String,
        val file: File,
        val durationMs: Long,
        val timestamp: Long = System.currentTimeMillis()
    )

    private val pendingVideos = ConcurrentHashMap<String, PendingTrack>()
    private val pendingAudios = ConcurrentHashMap<String, PendingTrack>()

    fun isDataSaverEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DATA_SAVER, false)
    }

    fun setDataSaverEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DATA_SAVER, enabled)
            .apply()
    }

    fun getCacheFolder(context: Context): File {
        val dir = File(context.cacheDir, "reels")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun getTempFolder(context: Context): File {
        val dir = File(context.cacheDir, "reels_tmp")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun enqueueDownload(context: Context, rawUrl: String, userAgent: String) {
        if (isDataSaverEnabled(context)) return
        if (!rawUrl.startsWith("http")) return
        if (!rawUrl.contains(".mp4") && !rawUrl.contains("cdninstagram") && !rawUrl.contains("fbcdn")) return

        val cleanUrl = stripByteRange(rawUrl)
        val fileId = hashUrlPath(cleanUrl)
        val targetFile = File(getCacheFolder(context), "$fileId.mp4")

        if (targetFile.exists() && targetFile.length() > MIN_VIDEO_BYTES) return
        if (inFlight.putIfAbsent(fileId, true) != null) return

        val appContext = context.applicationContext
        scope.launch {
            try {
                delay(800)
                if (isDataSaverEnabled(appContext)) return@launch

                downloadSemaphore.withPermit {
                    val tempFile = File(getTempFolder(appContext), "$fileId.tmp")
                    val connection = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 15000
                        readTimeout = 20000
                        setRequestProperty("User-Agent", userAgent)
                        val cookies = CookieManager.getInstance().getCookie(cleanUrl)
                        if (!cookies.isNullOrEmpty()) {
                            setRequestProperty("Cookie", cookies)
                        }
                    }

                    connection.connect()
                    if (connection.responseCode in 200..299) {
                        connection.inputStream.use { input ->
                            FileOutputStream(tempFile).use { output ->
                                input.copyTo(output, bufferSize = 16 * 1024)
                            }
                        }
                        if (tempFile.length() > 60_000L) {
                            processDownloadedTrack(appContext, fileId, tempFile)
                        } else {
                            tempFile.delete()
                        }
                    }
                    connection.disconnect()
                }
            } catch (_: Exception) {
                // Ignore aborted streams
            } finally {
                inFlight.remove(fileId)
            }
        }
    }

    private fun processDownloadedTrack(context: Context, fileId: String, tempFile: File) {
        val retriever = MediaMetadataRetriever()
        var hasVideo = false
        var hasAudio = false
        var durationMs = 0L

        try {
            retriever.setDataSource(tempFile.absolutePath)
            hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            tempFile.delete()
            return
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }

        if (!hasVideo && !hasAudio) {
            tempFile.delete()
            return
        }

        val finalTarget = File(getCacheFolder(context), "$fileId.mp4")

        // Progressive MP4 (already contains both video and audio)
        if (hasVideo && hasAudio) {
            if (tempFile.length() > MIN_VIDEO_BYTES) {
                if (finalTarget.exists()) finalTarget.delete()
                tempFile.renameTo(finalTarget)
                enforceStorageLimit(context)
            } else {
                tempFile.delete()
            }
            return
        }

        // DASH separate video-only or audio-only stream
        synchronized(muxLock) {
            cleanupStalePending()
            if (hasVideo) {
                if (tempFile.length() <= MIN_VIDEO_BYTES) {
                    tempFile.delete()
                    return
                }
                val matchingAudio = findMatchingTrack(pendingAudios, durationMs)
                if (matchingAudio != null) {
                    pendingAudios.remove(matchingAudio.id)
                    if (muxTracks(tempFile, matchingAudio.file, finalTarget)) {
                        tempFile.delete()
                        matchingAudio.file.delete()
                        enforceStorageLimit(context)
                        return
                    }
                }
                pendingVideos[fileId] = PendingTrack(fileId, tempFile, durationMs)
                scope.launch {
                    delay(3000)
                    val stillWaiting = pendingVideos.remove(fileId)
                    if (stillWaiting != null && stillWaiting.file.exists()) {
                        if (finalTarget.exists()) finalTarget.delete()
                        stillWaiting.file.renameTo(finalTarget)
                        enforceStorageLimit(context)
                    }
                }
            } else if (hasAudio) {
                val matchingVideo = findMatchingTrack(pendingVideos, durationMs)
                if (matchingVideo != null) {
                    pendingVideos.remove(matchingVideo.id)
                    val videoOutput = File(getCacheFolder(context), "${matchingVideo.id}.mp4")
                    if (muxTracks(matchingVideo.file, tempFile, videoOutput)) {
                        matchingVideo.file.delete()
                        tempFile.delete()
                        enforceStorageLimit(context)
                        return
                    }
                }
                pendingAudios[fileId] = PendingTrack(fileId, tempFile, durationMs)
            }
        }
    }

    private fun findMatchingTrack(
        pool: ConcurrentHashMap<String, PendingTrack>,
        targetDurationMs: Long
    ): PendingTrack? {
        if (targetDurationMs <= 0L) return null
        return pool.values.minByOrNull { abs(it.durationMs - targetDurationMs) }
            ?.takeIf { abs(it.durationMs - targetDurationMs) <= 750L }
    }

    private fun cleanupStalePending() {
        val cutoff = System.currentTimeMillis() - 15_000L
        pendingVideos.values.filter { it.timestamp < cutoff }.forEach {
            pendingVideos.remove(it.id)
            it.file.delete()
        }
        pendingAudios.values.filter { it.timestamp < cutoff }.forEach {
            pendingAudios.remove(it.id)
            it.file.delete()
        }
    }

    @SuppressLint("WrongConstant")
    private fun muxTracks(videoFile: File, audioFile: File, outputFile: File): Boolean {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null

        return try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            var videoTrackIndex = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until videoExtractor.trackCount) {
                val fmt = videoExtractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    videoTrackIndex = i
                    videoFormat = fmt
                    break
                }
            }

            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until audioExtractor.trackCount) {
                val fmt = audioExtractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }

            if (videoTrackIndex < 0 || audioTrackIndex < 0 || videoFormat == null || audioFormat == null) {
                return false
            }

            val tempMuxed = File(outputFile.parentFile, "${outputFile.name}.mux.tmp")
            muxer = MediaMuxer(tempMuxed.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideoTrack = muxer.addTrack(videoFormat)
            val outAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()

            val buffer = ByteBuffer.allocate(512 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()

            videoExtractor.selectTrack(videoTrackIndex)
            while (true) {
                val sampleSize = videoExtractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = videoExtractor.sampleTime
                bufferInfo.flags = videoExtractor.sampleFlags
                muxer.writeSampleData(outVideoTrack, buffer, bufferInfo)
                videoExtractor.advance()
            }

            audioExtractor.selectTrack(audioTrackIndex)
            while (true) {
                val sampleSize = audioExtractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = audioExtractor.sampleTime
                bufferInfo.flags = audioExtractor.sampleFlags
                muxer.writeSampleData(outAudioTrack, buffer, bufferInfo)
                audioExtractor.advance()
            }

            muxer.stop()
            muxer.release()
            muxer = null

            if (outputFile.exists()) outputFile.delete()
            tempMuxed.renameTo(outputFile)
        } catch (_: Exception) {
            false
        } finally {
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                videoExtractor.release()
            } catch (_: Exception) {
            }
            try {
                audioExtractor.release()
            } catch (_: Exception) {
            }
        }
    }

    fun getCachedReels(context: Context): List<File> {
        val files = getCacheFolder(context).listFiles { file ->
            file.isFile && file.name.endsWith(".mp4") && file.length() > MIN_VIDEO_BYTES
        } ?: return emptyList()
        return files.sortedByDescending { it.lastModified() }
    }

    fun getTotalSizeMB(context: Context): Double {
        val bytes = getCachedReels(context).sumOf { it.length() }
        return bytes / (1024.0 * 1024.0)
    }

    fun clearAll(context: Context) {
        getCacheFolder(context).listFiles()?.forEach { it.delete() }
        getTempFolder(context).listFiles()?.forEach { it.delete() }
    }

    private fun enforceStorageLimit(context: Context) {
        val files = getCachedReels(context).toMutableList()
        var totalSize = files.sumOf { it.length() }
        while (totalSize > MAX_CACHE_BYTES && files.isNotEmpty()) {
            val oldest = files.removeAt(files.size - 1)
            totalSize -= oldest.length()
            oldest.delete()
        }
    }

    private fun stripByteRange(url: String): String {
        return try {
            val uri = Uri.parse(url)
            val builder = uri.buildUpon().clearQuery()
            for (name in uri.queryParameterNames) {
                if (name != "bytestart" && name != "byteend") {
                    for (value in uri.getQueryParameters(name)) {
                        builder.appendQueryParameter(name, value)
                    }
                }
            }
            builder.build().toString()
        } catch (_: Exception) {
            url
        }
    }

    private fun hashUrlPath(url: String): String {
        val pathPart = try {
            Uri.parse(url).path ?: url
        } catch (_: Exception) {
            url
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(pathPart.toByteArray())
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }
}
