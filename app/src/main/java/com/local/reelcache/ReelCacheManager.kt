package com.local.reelcache

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

object ReelCacheManager {

    private const val MAX_CACHE_BYTES = 1024L * 1024L * 1024L // 1 GB limit
    private const val MIN_VIDEO_BYTES = 200_000L
    private const val MIN_AUDIO_BYTES = 8_000L
    private const val NORMAL_MAX_IN_FLIGHT = 12
    private const val BATCH_MAX_IN_FLIGHT = 32
    private const val MAX_SILENT_RETRIES = 2

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val inFlight = ConcurrentHashMap<String, Boolean>()
    private val downloadSemaphore = Semaphore(6)
    private val muxLock = Any()

    private val batchRemaining = AtomicInteger(0)
    var onBatchProgressListener: ((remaining: Int, newReelSaved: Boolean) -> Unit)? = null
    var onSilentReelRetryListener: (() -> Unit)? = null

    private data class CaptureRecord(
        val url: String,
        val userAgent: String,
        val timestamp: Long = System.currentTimeMillis()
    )

    private val recentCapturedUrls = ConcurrentHashMap<String, CaptureRecord>()
    private val retryCounts = ConcurrentHashMap<String, Int>()

    private data class PendingTrack(
        val id: String,
        val file: File,
        val durationMs: Long,
        val timestamp: Long = System.currentTimeMillis()
    )

    private val pendingVideos = ConcurrentHashMap<String, PendingTrack>()
    private val pendingAudios = ConcurrentHashMap<String, PendingTrack>()

    fun startBatchPreload(count: Int = 10) {
        batchRemaining.set(count)
        notifyBatchProgress(newReelSaved = false)
    }

    fun stopBatchPreload() {
        batchRemaining.set(0)
        notifyBatchProgress(newReelSaved = false)
    }

    fun getBatchRemaining(): Int = batchRemaining.get()

    private fun notifyBatchProgress(newReelSaved: Boolean) {
        val rem = batchRemaining.get()
        mainHandler.post {
            onBatchProgressListener?.invoke(rem, newReelSaved)
        }
    }

    private fun onUniqueReelSaved() {
        val prev = batchRemaining.get()
        if (prev > 0) {
            val updated = (prev - 1).coerceAtLeast(0)
            batchRemaining.set(updated)
            notifyBatchProgress(newReelSaved = true)
        }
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
        if (!rawUrl.startsWith("http")) return
        if (!rawUrl.contains(".mp4") && !rawUrl.contains("cdninstagram") && !rawUrl.contains("fbcdn")) return

        val maxLimit = if (batchRemaining.get() > 0) BATCH_MAX_IN_FLIGHT else NORMAL_MAX_IN_FLIGHT
        if (inFlight.size >= maxLimit) return

        val cleanUrl = stripByteRange(rawUrl)
        val fileId = hashUrlPath(cleanUrl)
        recentCapturedUrls[fileId] = CaptureRecord(cleanUrl, userAgent)
        pruneRecentUrls()

        val targetFile = File(getCacheFolder(context), "$fileId.mp4")
        if (targetFile.exists() && targetFile.length() > MIN_VIDEO_BYTES) {
            val existingInfo = inspectMedia(targetFile)
            if (existingInfo != null && existingInfo.hasVideo && existingInfo.hasAudio) {
                return
            }
            // Existing file lacks audio: delete it so we can re-download properly
            targetFile.delete()
        }

        if (inFlight.putIfAbsent(fileId, true) != null) return

        val appContext = context.applicationContext
        scope.launch {
            try {
                delay(150)
                downloadSemaphore.withPermit {
                    val tempFile = File(getTempFolder(appContext), "$fileId.tmp")
                    val connection = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 20000
                        readTimeout = 60000
                        setRequestProperty("User-Agent", userAgent)
                        setRequestProperty("Accept-Encoding", "identity")
                        val cookies = CookieManager.getInstance().getCookie(cleanUrl)
                        if (!cookies.isNullOrEmpty()) {
                            setRequestProperty("Cookie", cookies)
                        }
                    }

                    connection.connect()
                    if (connection.responseCode in 200..299) {
                        val expectedLength = connection.contentLengthLong
                        connection.inputStream.use { input ->
                            FileOutputStream(tempFile).use { output ->
                                input.copyTo(output, bufferSize = 32 * 1024)
                            }
                        }
                        val completeDownload = expectedLength <= 0L || tempFile.length() >= expectedLength
                        if (completeDownload && tempFile.length() > MIN_AUDIO_BYTES) {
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

    private fun triggerRetryForSilentTrack(context: Context, failedId: String) {
        val attempts = retryCounts.getOrDefault(failedId, 0)
        if (attempts >= MAX_SILENT_RETRIES) return
        retryCounts[failedId] = attempts + 1

        val record = recentCapturedUrls[failedId]
        val now = System.currentTimeMillis()
        // Re-enqueue this track and any nearby recent audio/video tracks captured around the same time
        val nearby = recentCapturedUrls.entries.filter { (_, rec) ->
            record == null || abs(rec.timestamp - record.timestamp) <= 10_000L
        }

        mainHandler.post {
            onSilentReelRetryListener?.invoke()
        }

        scope.launch {
            delay(800L)
            for ((id, rec) in nearby) {
                if (now - rec.timestamp <= 120_000L) {
                    inFlight.remove(id)
                    enqueueDownload(context, rec.url, rec.userAgent)
                }
            }
        }
    }

    private fun pruneRecentUrls() {
        val cutoff = System.currentTimeMillis() - 180_000L
        recentCapturedUrls.entries.removeIf { it.value.timestamp < cutoff }
    }

    private fun processDownloadedTrack(context: Context, fileId: String, tempFile: File) {
        val info = inspectMedia(tempFile)
        if (info == null || (!info.hasVideo && !info.hasAudio)) {
            tempFile.delete()
            return
        }

        val finalTarget = File(getCacheFolder(context), "$fileId.mp4")

        // Progressive MP4 already containing both video and audio
        if (info.hasVideo && info.hasAudio) {
            if (tempFile.length() > MIN_VIDEO_BYTES) {
                saveOrUpgradeUniqueReel(context, tempFile, finalTarget, info.durationMs, hasAudio = true)
            } else {
                tempFile.delete()
            }
            return
        }

        // DASH separate video-only or audio-only stream
        synchronized(muxLock) {
            cleanupStalePending()
            if (info.hasVideo) {
                if (tempFile.length() <= MIN_VIDEO_BYTES) {
                    tempFile.delete()
                    return
                }
                val matchingAudio = findMatchingTrack(pendingAudios, info.durationMs)
                if (matchingAudio != null) {
                    pendingAudios.remove(matchingAudio.id)
                    val muxedOut = File(getTempFolder(context), "$fileId.muxed.mp4")
                    if (muxTracks(tempFile, matchingAudio.file, muxedOut)) {
                        tempFile.delete()
                        matchingAudio.file.delete()
                        saveOrUpgradeUniqueReel(context, muxedOut, finalTarget, info.durationMs, hasAudio = true)
                        return
                    }
                }
                pendingVideos[fileId] = PendingTrack(fileId, tempFile, info.durationMs)
                scope.launch {
                    delay(18_000L)
                    val stillWaiting = pendingVideos.remove(fileId)
                    if (stillWaiting != null && stillWaiting.file.exists()) {
                        // Audio never arrived: delete silent video instead of saving it, and retry
                        stillWaiting.file.delete()
                        triggerRetryForSilentTrack(context, fileId)
                    }
                }
            } else if (info.hasAudio) {
                val matchingVideo = findMatchingTrack(pendingVideos, info.durationMs)
                if (matchingVideo != null) {
                    pendingVideos.remove(matchingVideo.id)
                    val videoTarget = File(getCacheFolder(context), "${matchingVideo.id}.mp4")
                    val muxedOut = File(getTempFolder(context), "${matchingVideo.id}.muxed.mp4")
                    if (muxTracks(matchingVideo.file, tempFile, muxedOut)) {
                        matchingVideo.file.delete()
                        tempFile.delete()
                        saveOrUpgradeUniqueReel(context, muxedOut, videoTarget, matchingVideo.durationMs, hasAudio = true)
                        return
                    }
                }
                if (attachAudioToSavedSilentReel(context, tempFile, info.durationMs)) {
                    tempFile.delete()
                    return
                }
                pendingAudios[fileId] = PendingTrack(fileId, tempFile, info.durationMs)
            }
            Unit
        }
    }

    private fun attachAudioToSavedSilentReel(
        context: Context,
        audioFile: File,
        audioDurationMs: Long
    ): Boolean {
        if (audioDurationMs <= 0L) return false
        val recentCutoff = System.currentTimeMillis() - 15 * 60 * 1000L
        val rawFiles = getCacheFolder(context).listFiles { file ->
            file.isFile && file.name.endsWith(".mp4") && file.length() > MIN_VIDEO_BYTES
        } ?: return false

        for (existing in rawFiles) {
            if (existing.lastModified() < recentCutoff) continue
            val existingInfo = inspectMedia(existing) ?: continue
            if (existingInfo.hasVideo && !existingInfo.hasAudio &&
                abs(existingInfo.durationMs - audioDurationMs) <= 2500L
            ) {
                val muxedOut = File(getTempFolder(context), "${existing.nameWithoutExtension}.retro.mp4")
                if (muxTracks(existing, audioFile, muxedOut)) {
                    existing.delete()
                    muxedOut.renameTo(existing)
                    enforceStorageLimit(context)
                    onUniqueReelSaved()
                    return true
                }
            }
        }
        return false
    }

    private fun saveOrUpgradeUniqueReel(
        context: Context,
        candidateFile: File,
        preferredTarget: File,
        durationMs: Long,
        hasAudio: Boolean
    ) {
        synchronized(muxLock) {
            if (!candidateFile.exists()) return
            if (!hasAudio) {
                candidateFile.delete()
                return
            }

            val recentCutoff = System.currentTimeMillis() - 15 * 60 * 1000L
            val existingReels = getCachedReels(context)

            for (existing in existingReels) {
                if (existing.lastModified() < recentCutoff) continue
                val existingInfo = inspectMedia(existing) ?: continue
                if (durationMs > 0L && abs(existingInfo.durationMs - durationMs) <= 800L) {
                    val audioUpgrade = hasAudio && !existingInfo.hasAudio
                    val sameAudioState = hasAudio == existingInfo.hasAudio
                    if (audioUpgrade || (sameAudioState && candidateFile.length() > existing.length())) {
                        existing.delete()
                        if (preferredTarget.exists()) preferredTarget.delete()
                        candidateFile.renameTo(preferredTarget)
                        enforceStorageLimit(context)
                    } else {
                        candidateFile.delete()
                    }
                    return
                }
            }

            if (preferredTarget.exists()) preferredTarget.delete()
            if (candidateFile.renameTo(preferredTarget)) {
                retryCounts.remove(preferredTarget.nameWithoutExtension)
                enforceStorageLimit(context)
                onUniqueReelSaved()
            }
            Unit
        }
    }

    private data class MediaInfo(
        val hasVideo: Boolean,
        val hasAudio: Boolean,
        val durationMs: Long
    )

    private fun inspectMedia(file: File): MediaInfo? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            MediaInfo(hasVideo, hasAudio, durationMs)
        } catch (_: Exception) {
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun findMatchingTrack(
        pool: ConcurrentHashMap<String, PendingTrack>,
        targetDurationMs: Long
    ): PendingTrack? {
        if (targetDurationMs <= 0L) return null
        return pool.values.minByOrNull { abs(it.durationMs - targetDurationMs) }
            ?.takeIf { abs(it.durationMs - targetDurationMs) <= 2500L }
    }

    private fun cleanupStalePending() {
        val cutoff = System.currentTimeMillis() - 60_000L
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

            if (outputFile.exists()) outputFile.delete()
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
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
            outputFile.exists() && outputFile.length() > MIN_VIDEO_BYTES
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

        val validReels = mutableListOf<File>()
        for (file in files) {
            val info = inspectMedia(file)
            if (info != null && info.hasVideo && info.hasAudio) {
                validReels.add(file)
            } else if (info != null && info.hasVideo && !info.hasAudio) {
                // Remove any legacy or broken silent Reel and retry downloading it
                val id = file.nameWithoutExtension
                file.delete()
                triggerRetryForSilentTrack(context, id)
            }
        }
        return validReels.sortedByDescending { it.lastModified() }
    }

    fun getTotalSizeMB(context: Context): Double {
        val bytes = getCachedReels(context).sumOf { it.length() }
        return bytes / (1024.0 * 1024.0)
    }

    fun clearAll(context: Context) {
        getCacheFolder(context).listFiles()?.forEach { it.delete() }
        getTempFolder(context).listFiles()?.forEach { it.delete() }
        recentCapturedUrls.clear()
        retryCounts.clear()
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
