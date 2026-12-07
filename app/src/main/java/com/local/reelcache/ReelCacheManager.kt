package com.local.reelcache

import android.content.Context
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
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object ReelCacheManager {

    private const val PREFS_NAME = "reel_cache_prefs"
    private const val KEY_DATA_SAVER = "data_saver_enabled"
    private const val MAX_CACHE_BYTES = 1024L * 1024L * 1024L // 1 GB limit
    private const val MIN_VIDEO_BYTES = 150_000L // Skip tiny audio/preview fragments

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Boolean>()
    private val downloadSemaphore = Semaphore(2)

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
                    val tempFile = File(getCacheFolder(appContext), "$fileId.tmp")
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
                        val contentType = connection.contentType ?: ""
                        if (!contentType.startsWith("audio/")) {
                            connection.inputStream.use { input ->
                                FileOutputStream(tempFile).use { output ->
                                    input.copyTo(output, bufferSize = 16 * 1024)
                                }
                            }
                            if (tempFile.length() > MIN_VIDEO_BYTES) {
                                if (targetFile.exists()) targetFile.delete()
                                tempFile.renameTo(targetFile)
                                enforceStorageLimit(appContext)
                            } else {
                                tempFile.delete()
                            }
                        }
                    }
                    connection.disconnect()
                }
            } catch (_: Exception) {
                // Ignore failed or aborted partial streams
            } finally {
                inFlight.remove(fileId)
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
