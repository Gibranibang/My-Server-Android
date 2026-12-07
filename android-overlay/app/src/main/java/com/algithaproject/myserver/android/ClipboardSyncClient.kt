package com.algithaproject.myserver.android

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Direct background HTTP client & SharedPreferences store for Universal Clipboard
 * and Auto-Screenshot Sync. Works even when the WebView / MainActivity is closed.
 */
object ClipboardSyncClient {
    private const val PREFS_NAME = "myserver_clip_sync"
    private const val KEY_BACKEND_URL = "backend_url"
    private const val KEY_AUTH_TOKEN = "auth_token"
    private const val KEY_SEND_TEXT = "send_text"
    private const val KEY_RECEIVE_TEXT = "receive_text"
    private const val KEY_SEND_IMAGE = "send_image"
    private const val KEY_RECEIVE_IMAGE = "receive_image"
    private const val KEY_LAST_SENT_TEXT = "last_sent_text"
    private const val KEY_LAST_RECEIVED_TEXT = "last_received_text"
    private const val KEY_LAST_SENT_IMAGE_HASH = "last_sent_image_hash"
    private const val KEY_LAST_CLIP_ID = "last_clip_id"
    private const val KEY_LAST_REMOTE_WRITE_MS = "last_remote_write_ms"
    private const val KEY_AUTO_DELETE_MINUTES = "auto_delete_minutes"
    private const val KEY_OWNED_IMAGES_JSON = "owned_received_images_json"

    private val ownedLedgerLock = Any()

    private val executor = Executors.newSingleThreadExecutor()

    fun saveConfig(
        context: Context,
        backendUrl: String,
        authToken: String,
        autoScreenshot: Boolean,
        autoText: Boolean
    ): Boolean {
        return saveGranularConfig(
            context,
            backendUrl,
            authToken,
            sendText = autoText,
            receiveText = autoText,
            sendImage = autoScreenshot,
            receiveImage = autoScreenshot
        )
    }

    fun saveGranularConfig(
        context: Context,
        backendUrl: String,
        authToken: String,
        sendText: Boolean,
        receiveText: Boolean,
        sendImage: Boolean,
        receiveImage: Boolean
    ): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cleanUrl = backendUrl.trim().trimEnd('/')
        val cleanTok = authToken.trim()
        val changed =
            prefs.getString(KEY_BACKEND_URL, "") != cleanUrl ||
                prefs.getString(KEY_AUTH_TOKEN, "") != cleanTok ||
                prefs.getBoolean(KEY_SEND_TEXT, true) != sendText ||
                prefs.getBoolean(KEY_RECEIVE_TEXT, true) != receiveText ||
                prefs.getBoolean(KEY_SEND_IMAGE, true) != sendImage ||
                prefs.getBoolean(KEY_RECEIVE_IMAGE, true) != receiveImage

        if (changed) {
            prefs.edit()
                .putString(KEY_BACKEND_URL, cleanUrl)
                .putString(KEY_AUTH_TOKEN, cleanTok)
                .putBoolean(KEY_SEND_TEXT, sendText)
                .putBoolean(KEY_RECEIVE_TEXT, receiveText)
                .putBoolean(KEY_SEND_IMAGE, sendImage)
                .putBoolean(KEY_RECEIVE_IMAGE, receiveImage)
                .apply()
        }
        return changed
    }

    fun getBackendUrl(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BACKEND_URL, "") ?: ""

    fun getAuthToken(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_AUTH_TOKEN, "") ?: ""

    fun isSendTextEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SEND_TEXT, true)

    fun isReceiveTextEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_RECEIVE_TEXT, true)

    fun isSendImageEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SEND_IMAGE, true)

    fun isReceiveImageEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_RECEIVE_IMAGE, true)

    fun isAnySyncEnabled(context: Context): Boolean =
        isSendTextEnabled(context) || isReceiveTextEnabled(context) ||
            isSendImageEnabled(context) || isReceiveImageEnabled(context)

    fun isAutoScreenshotEnabled(context: Context): Boolean = isSendImageEnabled(context)

    fun isAutoTextEnabled(context: Context): Boolean = isSendTextEnabled(context)

    fun getLastClipId(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_CLIP_ID, "") ?: ""

    fun setLastClipId(context: Context, clipId: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_CLIP_ID, clipId)
            .apply()
    }

    fun markRemoteWriteNow(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_REMOTE_WRITE_MS, System.currentTimeMillis())
            .apply()
    }

    fun getLastRemoteWriteMs(context: Context): Long =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_REMOTE_WRITE_MS, 0L)

    fun setAutoDeleteMinutes(context: Context, minutes: Int) {
        val clamped = minutes.coerceIn(0, 43200)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_AUTO_DELETE_MINUTES, clamped)
            .apply()
    }

    fun getAutoDeleteMinutes(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_AUTO_DELETE_MINUTES, 0)

    fun recordOwnedReceivedImage(context: Context, uriStr: String, displayName: String) {
        if (uriStr.isBlank() || displayName.isBlank()) return
        synchronized(ownedLedgerLock) {
            try {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val raw = prefs.getString(KEY_OWNED_IMAGES_JSON, "[]") ?: "[]"
                val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
                val entry = JSONObject().apply {
                    put("uri", uriStr)
                    put("name", displayName)
                    put("ts", System.currentTimeMillis())
                }
                arr.put(entry)
                val trimmed = JSONArray()
                val startIdx = (arr.length() - 200).coerceAtLeast(0)
                for (i in startIdx until arr.length()) {
                    trimmed.put(arr.get(i))
                }
                prefs.edit().putString(KEY_OWNED_IMAGES_JSON, trimmed.toString()).apply()
            } catch (_: Exception) {
            }
        }
    }

    fun pruneExpiredOwnedImages(context: Context): Int {
        val minutes = getAutoDeleteMinutes(context)
        if (minutes <= 0) return 0
        val cutoffMs = System.currentTimeMillis() - (minutes.toLong() * 60_000L)
        var deletedCount = 0
        synchronized(ownedLedgerLock) {
            try {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val raw = prefs.getString(KEY_OWNED_IMAGES_JSON, "[]") ?: "[]"
                val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
                if (arr.length() == 0) return 0

                val kept = JSONArray()
                var changed = false
                val proj = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    arrayOf(MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.RELATIVE_PATH)
                } else {
                    @Suppress("DEPRECATION")
                    arrayOf(MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.DATA)
                }

                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val uriStr = obj.optString("uri", "")
                    val expectedName = obj.optString("name", "")
                    val ts = obj.optLong("ts", 0L)
                    if (uriStr.isBlank() || expectedName.isBlank()) {
                        changed = true
                        continue
                    }
                    if (ts > cutoffMs) {
                        kept.put(obj)
                        continue
                    }
                    // Expired: double-verify exact URI + DISPLAY_NAME + Pictures/MyServer before deleting.
                    changed = true
                    try {
                        val uri = Uri.parse(uriStr)
                        var verified = false
                        context.contentResolver.query(uri, proj, null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                val curName = c.getString(0) ?: ""
                                val pathOrRel = c.getString(1) ?: ""
                                if (curName == expectedName && pathOrRel.contains("MyServer", ignoreCase = true)) {
                                    verified = true
                                }
                            }
                        }
                        if (verified) {
                            val rows = context.contentResolver.delete(uri, null, null)
                            if (rows > 0) deletedCount++
                        }
                    } catch (_: Exception) {
                    }
                }
                if (changed) {
                    prefs.edit().putString(KEY_OWNED_IMAGES_JSON, kept.toString()).apply()
                }
            } catch (_: Exception) {
            }
        }
        return deletedCount
    }

    fun setLastReceivedText(context: Context, text: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_RECEIVED_TEXT, text)
            .apply()
    }

    fun pushTextAsync(context: Context, rawText: String, force: Boolean = false, onDone: ((Boolean) -> Unit)? = null) {
        val text = rawText.trim()
        if (text.isEmpty() || text.startsWith("content://")) {
            onDone?.invoke(false)
            return
        }
        if (!force && !isSendTextEnabled(context)) {
            onDone?.invoke(false)
            return
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!force) {
            val lastSent = prefs.getString(KEY_LAST_SENT_TEXT, "") ?: ""
            val lastRecv = prefs.getString(KEY_LAST_RECEIVED_TEXT, "") ?: ""
            if (text == lastSent || text == lastRecv) {
                onDone?.invoke(false)
                return
            }
        }
        val baseUrl = getBackendUrl(context)
        val token = getAuthToken(context)
        if (baseUrl.isEmpty() || token.isEmpty()) {
            onDone?.invoke(false)
            return
        }

        prefs.edit().putString(KEY_LAST_SENT_TEXT, text).apply()
        executor.execute {
            var ok = false
            try {
                val conn = (URL("$baseUrl/api/v1/clipboard/push").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                val body = JSONObject().apply {
                    put("kind", "text")
                    put("text", text.take(100000))
                    put("device_name", "Android")
                }.toString().toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(body) }
                ok = conn.responseCode in 200..299
                conn.disconnect()
            } catch (_: Exception) {
            }
            onDone?.invoke(ok)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    fun pushClipboardImageUriAsync(
        context: Context,
        uri: Uri,
        force: Boolean = false,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        if (!force && !isSendImageEnabled(context)) {
            onDone?.invoke(false)
            return
        }
        executor.execute {
            try {
                val mime = context.contentResolver.getType(uri) ?: "image/png"
                if (!mime.startsWith("image/", ignoreCase = true)) {
                    onDone?.invoke(false)
                    return@execute
                }
                val baos = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                var total = 0
                val maxBytes = 15 * 1024 * 1024
                context.contentResolver.openInputStream(uri)?.use { inp ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) {
                            onDone?.invoke(false)
                            return@execute
                        }
                        baos.write(buf, 0, n)
                    }
                } ?: run {
                    onDone?.invoke(false)
                    return@execute
                }
                val bytes = baos.toByteArray()
                if (bytes.isEmpty()) {
                    onDone?.invoke(false)
                    return@execute
                }
                val ext = when {
                    mime.contains("jpeg", true) || mime.contains("jpg", true) -> "jpg"
                    mime.contains("webp", true) -> "webp"
                    mime.contains("gif", true) -> "gif"
                    else -> "png"
                }
                pushImageBytesAsync(
                    context,
                    bytes,
                    "clipboard_image_${System.currentTimeMillis()}.$ext",
                    mime,
                    force = force,
                    onDone = onDone
                )
            } catch (_: Exception) {
                onDone?.invoke(false)
            }
        }
    }

    fun pushImageBytesAsync(
        context: Context,
        bytes: ByteArray,
        filename: String,
        mimeType: String,
        force: Boolean = false,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        if (!force && !isSendImageEnabled(context)) {
            onDone?.invoke(false)
            return
        }
        if (bytes.isEmpty() || bytes.size > 15 * 1024 * 1024) {
            onDone?.invoke(false)
            return
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val digest = try { sha256Hex(bytes) } catch (_: Exception) { "" }
        if (!force && digest.isNotEmpty()) {
            val lastHash = prefs.getString(KEY_LAST_SENT_IMAGE_HASH, "") ?: ""
            if (digest == lastHash) {
                onDone?.invoke(false)
                return
            }
        }
        val baseUrl = getBackendUrl(context)
        val token = getAuthToken(context)
        if (baseUrl.isEmpty() || token.isEmpty()) {
            onDone?.invoke(false)
            return
        }
        if (digest.isNotEmpty()) {
            prefs.edit().putString(KEY_LAST_SENT_IMAGE_HASH, digest).apply()
        }

        executor.execute {
            var ok = false
            try {
                val boundary = "----MyServerBoundary${UUID.randomUUID().toString().replace("-", "")}"
                val conn = (URL("$baseUrl/api/v1/clipboard/push").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 10000
                    readTimeout = 20000
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                }
                DataOutputStream(conn.outputStream).use { out ->
                    out.writeBytes("--$boundary\r\n")
                    out.writeBytes("Content-Disposition: form-data; name=\"device_name\"\r\n\r\n")
                    out.writeBytes("Android\r\n")
                    out.writeBytes("--$boundary\r\n")
                    out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"$filename\"\r\n")
                    out.writeBytes("Content-Type: $mimeType\r\n\r\n")
                    out.write(bytes)
                    out.writeBytes("\r\n--$boundary--\r\n")
                    out.flush()
                }
                ok = conn.responseCode in 200..299
                conn.disconnect()
            } catch (_: Exception) {
            }
            onDone?.invoke(ok)
        }
    }
}
