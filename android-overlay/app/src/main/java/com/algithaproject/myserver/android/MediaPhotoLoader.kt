package com.algithaproject.myserver.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.min

object MediaPhotoLoader {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(3)

    private val maxCacheBytes: Int = run {
        val mem = Runtime.getRuntime().maxMemory()
        val eighth = (mem / 8L).toInt()
        val cap = 48 * 1024 * 1024
        min(eighth, cap).coerceAtLeast(8 * 1024 * 1024)
    }

    private val memoryCache = object : LruCache<String, Bitmap>(maxCacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun clearMemoryCache() {
        memoryCache.evictAll()
    }

    fun pruneDiskCache(
        context: Context,
        maxAgeMs: Long = 24L * 60L * 60L * 1000L,
        maxBytes: Long = 64L * 1024L * 1024L
    ) {
        val now = System.currentTimeMillis()
        val dirs = listOf(
            File(context.cacheDir, "media_viewer_cache"),
            File(context.cacheDir, "media_viewer_share")
        )
        for (dir in dirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            val files = try { dir.listFiles() } catch (_: Exception) { null } ?: continue
            val survivors = mutableListOf<File>()
            var totalBytes = 0L
            for (f in files) {
                if (!f.isFile) continue
                val expired = (now - f.lastModified()) > maxAgeMs
                val staleTmp = f.name.endsWith(".tmp") && (now - f.lastModified()) > 10L * 60L * 1000L
                if (expired || staleTmp) {
                    try { f.delete() } catch (_: Exception) {}
                } else {
                    survivors.add(f)
                    totalBytes += f.length()
                }
            }
            if (totalBytes > maxBytes) {
                survivors.sortBy { it.lastModified() }
                for (f in survivors) {
                    if (totalBytes <= maxBytes) break
                    val sz = f.length()
                    if (try { f.delete() } catch (_: Exception) { false }) {
                        totalBytes -= sz
                    }
                }
            }
        }
    }

    fun pruneDiskCacheAsync(context: Context) {
        val appCtx = context.applicationContext
        if (executor.isShutdown) return
        executor.execute {
            try { pruneDiskCache(appCtx) } catch (_: Exception) {}
        }
    }

    private fun cacheKey(item: MediaViewerItem, size: Int): String {
        return "${item.relativePath}|${item.mtime}|$size"
    }

    private fun isLocalPath(item: MediaViewerItem): Boolean {
        val p = item.relativePath
        return item.isLocal || p.startsWith("file://") || p.startsWith("/storage/") || p.startsWith("/sdcard/") || p.startsWith("/data/")
    }

    private fun localFileOf(item: MediaViewerItem): File {
        val p = item.relativePath
        return if (p.startsWith("file://")) {
            File(android.net.Uri.parse(p).path ?: p.removePrefix("file://"))
        } else {
            File(p)
        }
    }

    private fun buildRemoteThumbUrl(
        item: MediaViewerItem,
        backendOrigin: String,
        size: Int
    ): String {
        val encodedPath = URLEncoder.encode(item.relativePath, "UTF-8")
        val mParam = if (item.mtime.isNotBlank()) {
            "&m=${URLEncoder.encode(item.mtime, "UTF-8")}"
        } else {
            ""
        }
        return "$backendOrigin/api/v1/storage/thumbnail?path=$encodedPath&size=$size$mParam&v=4"
    }

    private fun buildRemoteStreamUrl(item: MediaViewerItem, backendOrigin: String): String {
        val encodedPath = URLEncoder.encode(item.relativePath, "UTF-8")
        return "$backendOrigin/api/v1/storage/stream?path=$encodedPath"
    }

    private fun fetchBytes(urlStr: String, authToken: String, connectMs: Int = 10000, readMs: Int = 20000): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectMs
                readTimeout = readMs
                requestMethod = "GET"
                if (authToken.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $authToken")
                }
            }
            if (conn.responseCode !in 200..299) null else conn.inputStream.use { it.readBytes() }
        } catch (_: Exception) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun downloadToCacheFile(
        context: Context,
        item: MediaViewerItem,
        urlStr: String,
        authToken: String
    ): File? {
        val dir = File(context.cacheDir, "media_viewer_cache")
        if (!dir.exists()) dir.mkdirs()
        val digest = MessageDigest.getInstance("MD5")
            .digest("${item.relativePath}|${item.mtime}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val ext = item.extension.ifBlank { ".bin" }
        val outFile = File(dir, "$digest$ext")
        if (outFile.exists() && outFile.length() > 0L) return outFile
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 30000
                requestMethod = "GET"
                if (authToken.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $authToken")
                }
            }
            if (conn.responseCode !in 200..299) return null
            val tmp = File(dir, "$digest.tmp")
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            tmp.renameTo(outFile)
            if (outFile.exists()) outFile else tmp
        } catch (_: Exception) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun computeInSampleSize(rawW: Int, rawH: Int, maxDim: Int): Int {
        var sample = 1
        while (rawW / sample > maxDim || rawH / sample > maxDim) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    private fun applyExifOrientation(bitmap: Bitmap, file: File): Bitmap {
        return try {
            val exif = ExifInterface(file.absolutePath)
            val orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }
                else -> return bitmap
            }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated != bitmap) bitmap.recycle()
            rotated
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun decodeBitmapBytes(bytes: ByteArray, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeLocalFile(file: File, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            applyExifOrientation(bmp, file)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    fun loadInto(
        context: Context,
        imageView: ImageView,
        item: MediaViewerItem,
        backendOrigin: String,
        authToken: String,
        sizeHint: Int = 1920,
        onFinished: ((Boolean) -> Unit)? = null
    ) {
        val tagKey = item.relativePath
        imageView.tag = tagKey

        val fullKey = cacheKey(item, sizeHint)
        val cachedFull = memoryCache.get(fullKey)
        if (cachedFull != null && !cachedFull.isRecycled && !item.isAnimated) {
            imageView.setImageBitmap(cachedFull)
            onFinished?.invoke(true)
            return
        }

        val fastKey = cacheKey(item, 256)
        val cachedFast = memoryCache.get(fastKey)
        if (cachedFast != null && !cachedFast.isRecycled) {
            imageView.setImageBitmap(cachedFast)
        } else {
            imageView.setImageDrawable(null)
        }

        val appCtx = context.applicationContext
        executor.execute {
            if (isLocalPath(item)) {
                val file = localFileOf(item)
                if (!file.exists()) {
                    mainHandler.post { if (imageView.tag == tagKey) onFinished?.invoke(false) }
                    return@execute
                }
                if (item.isAnimated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try {
                        val src = ImageDecoder.createSource(file)
                        val drawable = ImageDecoder.decodeDrawable(src)
                        mainHandler.post {
                            if (imageView.tag != tagKey) return@post
                            imageView.setImageDrawable(drawable)
                            (drawable as? AnimatedImageDrawable)?.start()
                            onFinished?.invoke(true)
                        }
                        return@execute
                    } catch (_: Exception) {
                    }
                }
                val bmp = decodeLocalFile(file, 2048)
                if (bmp != null) memoryCache.put(fullKey, bmp)
                mainHandler.post {
                    if (imageView.tag != tagKey) return@post
                    if (bmp != null) {
                        imageView.setImageBitmap(bmp)
                        onFinished?.invoke(true)
                    } else {
                        onFinished?.invoke(false)
                    }
                }
                return@execute
            }

            if (backendOrigin.isBlank()) {
                mainHandler.post { if (imageView.tag == tagKey) onFinished?.invoke(false) }
                return@execute
            }

            // Step A: fast 256px thumb for immediate feedback
            if (cachedFast == null) {
                val fastBytes = fetchBytes(buildRemoteThumbUrl(item, backendOrigin, 256), authToken, 6000, 10000)
                if (fastBytes != null) {
                    val fastBmp = decodeBitmapBytes(fastBytes, 512)
                    if (fastBmp != null) {
                        memoryCache.put(fastKey, fastBmp)
                        mainHandler.post {
                            if (imageView.tag == tagKey) {
                                imageView.setImageBitmap(fastBmp)
                            }
                        }
                    }
                }
            }

            // Step B: animated GIF/WebP via ImageDecoder on API 28+
            if (item.isAnimated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val file = downloadToCacheFile(appCtx, item, buildRemoteStreamUrl(item, backendOrigin), authToken)
                if (file != null) {
                    try {
                        val src = ImageDecoder.createSource(file)
                        val drawable = ImageDecoder.decodeDrawable(src)
                        mainHandler.post {
                            if (imageView.tag != tagKey) return@post
                            imageView.setImageDrawable(drawable)
                            (drawable as? AnimatedImageDrawable)?.start()
                            onFinished?.invoke(true)
                        }
                        return@execute
                    } catch (_: Exception) {
                    }
                }
            }

            // Step C: high-res thumbnail with fallback to raw stream
            val hiBytes = fetchBytes(buildRemoteThumbUrl(item, backendOrigin, sizeHint), authToken)
                ?: fetchBytes(buildRemoteStreamUrl(item, backendOrigin), authToken)
            val hiBmp = if (hiBytes != null) decodeBitmapBytes(hiBytes, sizeHint.coerceAtLeast(1920)) else null
            if (hiBmp != null) {
                memoryCache.put(fullKey, hiBmp)
            }
            mainHandler.post {
                if (imageView.tag != tagKey) return@post
                if (hiBmp != null) {
                    imageView.setImageBitmap(hiBmp)
                    onFinished?.invoke(true)
                } else {
                    onFinished?.invoke(cachedFast != null)
                }
            }
        }
    }

    fun loadVideoPoster(
        context: Context,
        imageView: ImageView,
        item: MediaViewerItem,
        backendOrigin: String,
        authToken: String
    ) {
        if (item.isLocal) {
            imageView.setImageDrawable(null)
            return
        }
        loadInto(context, imageView, item, backendOrigin, authToken, sizeHint = 1280, onFinished = null)
    }

    fun preloadThumb(
        context: Context,
        item: MediaViewerItem,
        backendOrigin: String,
        authToken: String
    ) {
        if (backendOrigin.isBlank() || isLocalPath(item)) return
        val targetSize = if (item.isVideo) 1280 else 1920
        val key = cacheKey(item, targetSize)
        if (memoryCache.get(key) != null) return
        executor.execute {
            if (memoryCache.get(key) != null) return@execute
            val bytes = fetchBytes(buildRemoteThumbUrl(item, backendOrigin, targetSize), authToken, 6000, 12000)
            if (bytes != null) {
                val bmp = decodeBitmapBytes(bytes, targetSize)
                if (bmp != null) memoryCache.put(key, bmp)
            }
        }
    }
}
