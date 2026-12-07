package com.algithaproject.myserver.android

import android.content.Context
import org.json.JSONObject
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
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
    private const val KEY_LAST_CLIP_ID = "last_clip_id"
    private const val KEY_LAST_REMOTE_WRITE_MS = "last_remote_write_ms"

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

    fun pushImageBytesAsync(
        context: Context,
        bytes: ByteArray,
        filename: String,
        mimeType: String,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        if (!isSendImageEnabled(context)) {
            onDone?.invoke(false)
            return
        }
        if (bytes.isEmpty() || bytes.size > 15 * 1024 * 1024) {
            onDone?.invoke(false)
            return
        }
        val baseUrl = getBackendUrl(context)
        val token = getAuthToken(context)
        if (baseUrl.isEmpty() || token.isEmpty()) {
            onDone?.invoke(false)
            return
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
