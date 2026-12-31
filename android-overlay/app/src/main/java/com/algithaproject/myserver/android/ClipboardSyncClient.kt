package com.algithaproject.myserver.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Direct background HTTP client and SharedPreferences store for multi-device
 * Universal Clipboard, streaming image sync, protected apps, and pause state.
 */
object ClipboardSyncClient {
    private const val PREFS_NAME = "myserver_clip_sync"
    private const val KEY_BACKEND_URL = "backend_url"
    private const val KEY_SECONDARY_BACKEND_URL = "secondary_backend_url"
    private const val KEY_AUTH_TOKEN = "auth_token"
    private const val KEY_AUTH_TOKEN_ENC = "auth_token_enc"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEYSTORE_ALIAS = "myserver_clip_token_key"
    private const val KEY_ACTIVE_USERNAME = "active_username"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_SEND_TEXT = "send_text"
    private const val KEY_RECEIVE_TEXT = "receive_text"
    private const val KEY_SEND_IMAGE = "send_image"
    private const val KEY_RECEIVE_IMAGE = "receive_image"
    private const val KEY_LAST_SENT_TEXT = "last_sent_text"
    private const val KEY_LAST_SENT_TEXT_HASH = "last_sent_text_hash"
    private const val KEY_LAST_RECEIVED_TEXT = "last_received_text"
    private const val KEY_LAST_SENT_IMAGE_HASH = "last_sent_image_hash"
    private const val KEY_LAST_RECEIVED_IMAGE_HASH = "last_received_image_hash"
    private const val KEY_LAST_CLIP_ID = "last_clip_id"
    private const val KEY_LAST_REMOTE_WRITE_MS = "last_remote_write_ms"
    private const val KEY_AUTO_DELETE_MINUTES = "auto_delete_minutes"
    private const val KEY_OWNED_IMAGES_JSON = "owned_received_images_json"
    private const val KEY_PROTECTED_APPS_JSON = "protected_apps_json"
    private const val KEY_AUTO_DISABLE_A11Y = "auto_disable_a11y_on_protected"
    private const val KEY_SYNC_PAUSED = "sync_paused"
    private const val KEY_AUTO_REENABLE_PENDING = "auto_reenable_pending"
    private const val KEY_SAW_PROTECTED_AFTER_PAUSE = "saw_protected_after_pause"
    private const val KEY_MOBILE_SHARE_FOLDER_URI = "mobile_share_folder_uri"
    private const val KEY_MOBILE_SHARE_FOLDER_LABEL = "mobile_share_folder_label"
    private const val KEY_LAST_MOBILE_FILE_ID = "last_mobile_file_id"
    private const val KEY_MOBILE_SHARE_ENABLED = "mobile_share_enabled"
    private const val KEY_MOBILE_SHARE_AUTO_EXTRACT = "mobile_share_auto_extract"
    const val DEFAULT_MOBILE_SHARE_LABEL = "Downloads/My-Server"

    const val NOTIFICATION_ID_PAUSED = 4111
    private const val PAUSED_CHANNEL_ID = "myserver_clipboard_alerts"
    private const val MAX_IMAGE_BYTES = 25 * 1024 * 1024

    private val ownedLedgerLock = Any()
    private val protectedLock = Any()
    private val tokenCryptoLock = Any()
    private val debugLock = Any()
    private val debugEvents = ArrayDeque<String>(24)

    @Volatile
    private var protectedAppActiveFlag: Boolean = false

    @Volatile
    private var inFlightTextHash: String = ""

    private val executor = Executors.newSingleThreadExecutor()

    fun logDebug(tag: String, msg: String) {
        synchronized(debugLock) {
            try {
                val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
                if (debugEvents.size >= 24) debugEvents.removeFirst()
                debugEvents.addLast("$ts [$tag] $msg")
            } catch (_: Exception) {
            }
        }
    }

    fun getDebugLogText(): String {
        synchronized(debugLock) {
            return if (debugEvents.isEmpty()) {
                "No clipboard events recorded yet."
            } else {
                debugEvents.joinToString("\n")
            }
        }
    }

    fun clearDebugLog() {
        synchronized(debugLock) {
            debugEvents.clear()
        }
    }

    fun getMobileShareFolderUri(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_MOBILE_SHARE_FOLDER_URI, "") ?: ""
    }

    fun getMobileShareFolderLabel(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lbl = prefs.getString(KEY_MOBILE_SHARE_FOLDER_LABEL, "") ?: ""
        return if (lbl.isNotBlank()) lbl else DEFAULT_MOBILE_SHARE_LABEL
    }

    fun setMobileShareFolder(context: Context, uri: String, label: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_MOBILE_SHARE_FOLDER_URI, uri.trim())
            .putString(KEY_MOBILE_SHARE_FOLDER_LABEL, label.trim().ifEmpty { DEFAULT_MOBILE_SHARE_LABEL })
            .apply()
    }

    fun resetMobileShareFolder(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .remove(KEY_MOBILE_SHARE_FOLDER_URI)
            .remove(KEY_MOBILE_SHARE_FOLDER_LABEL)
            .apply()
    }

    fun getLastMobileFileId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LAST_MOBILE_FILE_ID, "") ?: ""
    }

    fun setLastMobileFileId(context: Context, id: String) {
        val clean = id.trim()
        if (clean.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawSeen = prefs.getString("seen_mobile_file_ids", "") ?: ""
        val seen = rawSeen.split(',').map { it.trim() }.filter { it.isNotEmpty() && it != clean }.toMutableList()
        seen.add(0, clean)
        val trimmedSeen = seen.take(40).joinToString(",")
        prefs.edit()
            .putString(KEY_LAST_MOBILE_FILE_ID, clean)
            .putString("seen_mobile_file_ids", trimmedSeen)
            .apply()
    }

    fun hasSeenMobileFileId(context: Context, id: String): Boolean {
        val clean = id.trim()
        if (clean.isEmpty()) return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (clean == (prefs.getString(KEY_LAST_MOBILE_FILE_ID, "") ?: "")) return true
        val rawSeen = prefs.getString("seen_mobile_file_ids", "") ?: ""
        return rawSeen.split(',').any { it.trim() == clean }
    }

    fun isMobileShareEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_MOBILE_SHARE_ENABLED, true)

    fun setMobileShareEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_MOBILE_SHARE_ENABLED, enabled).apply()
    }

    fun isMobileShareAutoExtractEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_MOBILE_SHARE_AUTO_EXTRACT, true)

    fun setMobileShareAutoExtractEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_MOBILE_SHARE_AUTO_EXTRACT, enabled).apply()
    }

    fun isAnyBackgroundServiceNeeded(context: Context): Boolean =
        isAnySyncEnabled(context) || isMobileShareEnabled(context)

    fun getDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, "") ?: ""
        if (existing.isNotBlank()) return existing
        val generated = UUID.randomUUID().toString().replace("-", "")
        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    fun getDeviceName(): String {
        val manufacturer = (Build.MANUFACTURER ?: "").trim()
        val model = (Build.MODEL ?: "").trim()
        val combined = when {
            model.isEmpty() && manufacturer.isEmpty() -> "Android"
            manufacturer.isEmpty() -> model
            model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "${manufacturer.replaceFirstChar { it.uppercase() }} $model"
        }
        return combined.take(64).ifBlank { "Android" }
    }

    fun isSensitiveClip(clip: ClipData?): Boolean {
        val extras = clip?.description?.extras ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)) return true
            }
            extras.getBoolean("android.content.extra.IS_SENSITIVE", false)
        } catch (_: Exception) {
            false
        }
    }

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
        receiveImage: Boolean,
        username: String = ""
    ): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cleanUrl = backendUrl.trim().trimEnd('/')
        val cleanTok = authToken.trim()
        val cleanUser = username.trim().lowercase()
        val prevUrl = prefs.getString(KEY_BACKEND_URL, "") ?: ""
        val prevTok = getAuthToken(context)
        val prevUser = prefs.getString(KEY_ACTIVE_USERNAME, "") ?: ""
        val identityChanged = prevUrl != cleanUrl || prevTok != cleanTok || (cleanUser.isNotEmpty() && prevUser != cleanUser)
        val changed =
            identityChanged ||
                prefs.getBoolean(KEY_SEND_TEXT, true) != sendText ||
                prefs.getBoolean(KEY_RECEIVE_TEXT, true) != receiveText ||
                prefs.getBoolean(KEY_SEND_IMAGE, true) != sendImage ||
                prefs.getBoolean(KEY_RECEIVE_IMAGE, true) != receiveImage

        if (changed) {
            val ed = prefs.edit()
                .putString(KEY_BACKEND_URL, cleanUrl)
                .putBoolean(KEY_SEND_TEXT, sendText)
                .putBoolean(KEY_RECEIVE_TEXT, receiveText)
                .putBoolean(KEY_SEND_IMAGE, sendImage)
                .putBoolean(KEY_RECEIVE_IMAGE, receiveImage)
            if (cleanUser.isNotEmpty()) {
                ed.putString(KEY_ACTIVE_USERNAME, cleanUser)
            } else if (cleanTok.isEmpty()) {
                ed.remove(KEY_ACTIVE_USERNAME)
            }
            if (identityChanged) {
                ed.putString(KEY_LAST_CLIP_ID, "")
                ed.putString(KEY_LAST_SENT_TEXT, "")
                ed.putString(KEY_LAST_SENT_TEXT_HASH, "")
                ed.putString(KEY_LAST_RECEIVED_TEXT, "")
            }
            ed.apply()
            storeAuthToken(prefs, cleanTok)
        }
        return changed
    }

    fun getActiveUsername(context: Context): String =
        (context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_USERNAME, "") ?: "").trim().lowercase()

    fun clearAuthSession(context: Context) {
        synchronized(tokenCryptoLock) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .remove(KEY_AUTH_TOKEN)
                .remove(KEY_AUTH_TOKEN_ENC)
                .remove(KEY_ACTIVE_USERNAME)
                .remove(KEY_LAST_CLIP_ID)
                .remove(KEY_LAST_SENT_TEXT)
                .remove(KEY_LAST_SENT_TEXT_HASH)
                .remove(KEY_LAST_RECEIVED_TEXT)
                .remove(KEY_LAST_SENT_IMAGE_HASH)
                .remove(KEY_LAST_RECEIVED_IMAGE_HASH)
                .apply()
        }
    }

    private fun getOrCreateTokenKey(): SecretKey? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER)
            ks.load(null)
            val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            kg.init(spec)
            kg.generateKey()
        } catch (_: Throwable) {
            null
        }
    }

    private fun storeAuthToken(prefs: android.content.SharedPreferences, plainToken: String) {
        val clean = plainToken.trim()
        synchronized(tokenCryptoLock) {
            if (clean.isEmpty()) {
                prefs.edit()
                    .remove(KEY_AUTH_TOKEN)
                    .remove(KEY_AUTH_TOKEN_ENC)
                    .apply()
                return
            }
            val key = getOrCreateTokenKey()
            if (key != null) {
                try {
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE, key)
                    val iv = cipher.iv
                    val encrypted = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
                    val combined = ByteArray(iv.size + encrypted.size)
                    System.arraycopy(iv, 0, combined, 0, iv.size)
                    System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
                    val b64 = Base64.encodeToString(combined, Base64.NO_WRAP)
                    prefs.edit()
                        .putString(KEY_AUTH_TOKEN_ENC, b64)
                        .remove(KEY_AUTH_TOKEN)
                        .apply()
                    return
                } catch (_: Throwable) {
                }
            }
            prefs.edit()
                .putString(KEY_AUTH_TOKEN, clean)
                .remove(KEY_AUTH_TOKEN_ENC)
                .apply()
        }
    }

    fun getBackendUrl(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BACKEND_URL, "") ?: ""

    fun setSecondaryBackendUrl(context: Context, url: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_SECONDARY_BACKEND_URL, url.trim().trimEnd('/'))
            .apply()
    }

    fun getSecondaryBackendUrl(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SECONDARY_BACKEND_URL, "") ?: ""

    fun getCandidateBackendUrls(context: Context): List<String> {
        val out = LinkedHashSet<String>()
        val u1 = getBackendUrl(context).trim().trimEnd('/')
        val u2 = getSecondaryBackendUrl(context).trim().trimEnd('/')
        if (u1.startsWith("http://") || u1.startsWith("https://")) out.add(u1)
        if (u2.startsWith("http://") || u2.startsWith("https://")) out.add(u2)
        return out.toList()
    }

    fun getAuthToken(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(tokenCryptoLock) {
            val enc = prefs.getString(KEY_AUTH_TOKEN_ENC, "")?.trim().orEmpty()
            if (enc.isNotEmpty()) {
                try {
                    val key = getOrCreateTokenKey()
                    if (key != null) {
                        val combined = Base64.decode(enc, Base64.NO_WRAP)
                        if (combined.size > 12) {
                            val iv = combined.copyOfRange(0, 12)
                            val cipherText = combined.copyOfRange(12, combined.size)
                            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                            val plain = String(cipher.doFinal(cipherText), Charsets.UTF_8).trim()
                            if (plain.isNotEmpty()) return plain
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            val legacyPlain = prefs.getString(KEY_AUTH_TOKEN, "")?.trim().orEmpty()
            if (legacyPlain.isNotEmpty()) {
                storeAuthToken(prefs, legacyPlain)
                return legacyPlain
            }
            return ""
        }
    }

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

    fun getLastSentTextHash(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_SENT_TEXT_HASH, "") ?: ""

    fun getLastSentImageHash(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_SENT_IMAGE_HASH, "") ?: ""

    fun setLastReceivedImageHash(context: Context, hash: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_RECEIVED_IMAGE_HASH, hash)
            .apply()
    }

    fun getLastReceivedImageHash(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_RECEIVED_IMAGE_HASH, "") ?: ""

    fun isSyncPaused(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SYNC_PAUSED, false)

    fun setSyncPaused(context: Context, paused: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_SYNC_PAUSED, paused)
            .apply()
    }

    fun isAutoReenablePending(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_REENABLE_PENDING, false)

    fun setAutoReenablePending(context: Context, pending: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_REENABLE_PENDING, pending)
            .apply()
    }

    fun hasSawProtectedAfterPause(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SAW_PROTECTED_AFTER_PAUSE, false)

    fun setSawProtectedAfterPause(context: Context, saw: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_SAW_PROTECTED_AFTER_PAUSE, saw)
            .apply()
    }

    fun isProtectedAppActive(): Boolean = protectedAppActiveFlag

    fun setProtectedAppActive(active: Boolean) {
        protectedAppActiveFlag = active
    }

    fun isAutoDisableA11yOnProtected(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_DISABLE_A11Y, false)

    fun setAutoDisableA11yOnProtected(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_DISABLE_A11Y, enabled)
            .apply()
    }

    fun getProtectedPackages(context: Context): Set<String> {
        synchronized(protectedLock) {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_PROTECTED_APPS_JSON, "[]") ?: "[]"
            val out = LinkedHashSet<String>()
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val pkg = arr.optString(i, "").trim()
                    if (pkg.isNotEmpty()) out.add(pkg)
                }
            } catch (_: Exception) {
            }
            return out
        }
    }

    fun setProtectedPackages(context: Context, pkgs: Set<String>) {
        synchronized(protectedLock) {
            val arr = JSONArray()
            pkgs.map { it.trim() }.filter { it.isNotEmpty() }.sorted().forEach { arr.put(it) }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_PROTECTED_APPS_JSON, arr.toString())
                .apply()
        }
    }

    fun isProtectedPackage(context: Context, pkg: String): Boolean {
        if (pkg.isBlank()) return false
        return getProtectedPackages(context).contains(pkg)
    }

    fun isProcessTextEnabled(context: Context): Boolean {
        return try {
            val comp = ComponentName(context, ClipboardProcessTextActivity::class.java)
            val state = context.packageManager.getComponentEnabledSetting(comp)
            state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } catch (_: Exception) {
            true
        }
    }

    fun setProcessTextEnabled(context: Context, enabled: Boolean) {
        try {
            val comp = ComponentName(context, ClipboardProcessTextActivity::class.java)
            val newState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            context.packageManager.setComponentEnabledSetting(
                comp,
                newState,
                PackageManager.DONT_KILL_APP
            )
        } catch (_: Exception) {
        }
    }

    fun buildServiceActionPendingIntent(context: Context, reqCode: Int, action: String): PendingIntent {
        val intent = Intent(context, ClipboardSyncService::class.java).apply {
            this.action = action
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                putExtra(ClipboardSyncService.EXTRA_STARTED_AS_FOREGROUND, true)
            }
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(context, reqCode, intent, flags)
        } else {
            PendingIntent.getService(context, reqCode, intent, flags)
        }
    }

    fun showAccessPausedNotification(context: Context) {
        try {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    PAUSED_CHANNEL_ID,
                    "Clipboard Alerts",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Notifications for received screenshots and paused clipboard access"
                }
                nm.createNotificationChannel(ch)
            }
            val canDirectEnable = PrivilegedBridge.hasWriteSecureSettings(context)
            val a11yPending = if (canDirectEnable) {
                buildServiceActionPendingIntent(
                    context,
                    41,
                    ClipboardSyncService.ACTION_REENABLE_ACCESS
                )
            } else {
                PendingIntent.getActivity(
                    context,
                    41,
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val resumePending = buildServiceActionPendingIntent(
                context,
                42,
                ClipboardSyncService.ACTION_RESUME_SYNC
            )
            val bodyText = if (canDirectEnable) {
                "Tap to re-enable background copy access in 1 tap."
            } else {
                "Tap to re-enable background copy access in Android Settings."
            }
            val notif = NotificationCompat.Builder(context, PAUSED_CHANNEL_ID)
                .setContentTitle("Clipboard access paused")
                .setContentText(bodyText)
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setAutoCancel(true)
                .setContentIntent(a11yPending)
                .addAction(0, "Re-enable", a11yPending)
                .addAction(0, "Resume sync", resumePending)
                .build()
            nm.notify(NOTIFICATION_ID_PAUSED, notif)
        } catch (_: Exception) {
        }
    }

    fun cancelAccessPausedNotification(context: Context) {
        try {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm?.cancel(NOTIFICATION_ID_PAUSED)
        } catch (_: Exception) {
        }
    }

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

    private fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    fun sha256Text(text: String): String {
        return try {
            sha256Hex(text.toByteArray(Charsets.UTF_8))
        } catch (_: Exception) {
            ""
        }
    }

    fun pushTextAsync(context: Context, rawText: String, force: Boolean = false, onDone: ((Boolean) -> Unit)? = null) {
        val text = rawText.trim()
        if (text.isEmpty() || text.startsWith("content://")) {
            logDebug("PUSH", "skip:empty_or_uri")
            onDone?.invoke(false)
            return
        }
        if (!force && (!isSendTextEnabled(context) || isSyncPaused(context) || isProtectedAppActive())) {
            logDebug("PUSH", "skip:gate send=${isSendTextEnabled(context)} paused=${isSyncPaused(context)} prot=${isProtectedAppActive()}")
            onDone?.invoke(false)
            return
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!force) {
            val lastSent = prefs.getString(KEY_LAST_SENT_TEXT, "") ?: ""
            val lastRecv = prefs.getString(KEY_LAST_RECEIVED_TEXT, "") ?: ""
            if (text == lastSent || text == lastRecv) {
                logDebug("PUSH", "skip:dedupe len=${text.length}")
                onDone?.invoke(false)
                return
            }
        }
        val candidates = getCandidateBackendUrls(context)
        val token = getAuthToken(context)
        if (candidates.isEmpty() || token.isEmpty()) {
            logDebug("PUSH", "skip:no_auth url=${candidates.isNotEmpty()} tok=${token.isNotEmpty()}")
            onDone?.invoke(false)
            return
        }

        val bounded = text.take(100000)
        val textHash = sha256Text(bounded)
        if (!force && textHash.isNotEmpty() && textHash == inFlightTextHash) {
            logDebug("PUSH", "skip:in_flight")
            onDone?.invoke(false)
            return
        }
        inFlightTextHash = textHash
        val devId = getDeviceId(context)
        val devName = getDeviceName()

        executor.execute {
            var ok = false
            try {
                val body = JSONObject().apply {
                    put("kind", "text")
                    put("text", bounded)
                    put("device_id", devId)
                    put("device_name", devName)
                }.toString().toByteArray(Charsets.UTF_8)
                for (baseUrl in candidates) {
                    var conn: HttpURLConnection? = null
                    try {
                        conn = (URL("$baseUrl/api/v1/clipboard/push").openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            connectTimeout = 8000
                            readTimeout = 8000
                            doOutput = true
                            setRequestProperty("Authorization", "Bearer $token")
                            setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        }
                        conn.outputStream.use { it.write(body) }
                        val code = conn.responseCode
                        ok = code in 200..299
                        logDebug("PUSH", "POST text len=${bounded.length} -> HTTP $code")
                        if (ok) {
                            prefs.edit()
                                .putString(KEY_LAST_SENT_TEXT, text)
                                .putString(KEY_LAST_SENT_TEXT_HASH, textHash)
                                .apply()
                            break
                        }
                        if (code in 400..499 && code != 429) {
                            break
                        }
                    } catch (e: Exception) {
                        logDebug("PUSH", "err:${e.javaClass.simpleName}:${e.message}")
                    } finally {
                        conn?.disconnect()
                    }
                }
            } finally {
                if (inFlightTextHash == textHash) inFlightTextHash = ""
            }
            onDone?.invoke(ok)
        }
    }

    fun pushClipboardImageUriAsync(
        context: Context,
        uri: Uri,
        force: Boolean = false,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        pushImageUriStreamAsync(context, uri, filename = null, mimeType = null, force = force, onDone = onDone)
    }

    fun pushImageUriStreamAsync(
        context: Context,
        uri: Uri,
        filename: String? = null,
        mimeType: String? = null,
        force: Boolean = false,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        if (!force && (!isSendImageEnabled(context) || isSyncPaused(context) || isProtectedAppActive())) {
            onDone?.invoke(false)
            return
        }
        val candidates = getCandidateBackendUrls(context)
        val token = getAuthToken(context)
        if (candidates.isEmpty() || token.isEmpty()) {
            onDone?.invoke(false)
            return
        }
        val appCtx = context.applicationContext
        val devId = getDeviceId(appCtx)
        val devName = getDeviceName()

        executor.execute {
            var ok = false
            try {
                val resolvedMime = try {
                    appCtx.contentResolver.getType(uri)
                } catch (_: Exception) {
                    null
                } ?: mimeType ?: "image/png"
                if (!resolvedMime.startsWith("image/", ignoreCase = true)) {
                    onDone?.invoke(false)
                    return@execute
                }

                // Pass 1: streaming SHA-256 + byte count without holding image in RAM.
                val md = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(32768)
                var totalBytes = 0L
                val opened1 = try {
                    appCtx.contentResolver.openInputStream(uri)
                } catch (_: SecurityException) {
                    null
                }
                if (opened1 == null) {
                    onDone?.invoke(false)
                    return@execute
                }
                opened1.use { inp ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        totalBytes += n
                        if (totalBytes > MAX_IMAGE_BYTES.toLong()) {
                            onDone?.invoke(false)
                            return@execute
                        }
                        md.update(buf, 0, n)
                    }
                }
                if (totalBytes <= 0L) {
                    onDone?.invoke(false)
                    return@execute
                }

                val digest = md.digest().joinToString("") { "%02x".format(it) }
                val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                if (!force) {
                    val lastSent = prefs.getString(KEY_LAST_SENT_IMAGE_HASH, "") ?: ""
                    val lastRecv = prefs.getString(KEY_LAST_RECEIVED_IMAGE_HASH, "") ?: ""
                    if (digest == lastSent || digest == lastRecv) {
                        onDone?.invoke(false)
                        return@execute
                    }
                }

                val ext = when {
                    resolvedMime.contains("jpeg", true) || resolvedMime.contains("jpg", true) -> "jpg"
                    resolvedMime.contains("webp", true) -> "webp"
                    resolvedMime.contains("gif", true) -> "gif"
                    else -> "png"
                }
                val safeFilename = (filename?.takeIf { it.isNotBlank() }
                    ?: "clipboard_image_${System.currentTimeMillis()}.$ext")
                    .replace("\"", "_")

                val boundary = "----MyServerBoundary${UUID.randomUUID().toString().replace("-", "")}"
                val prefix = buildString {
                    append("--").append(boundary).append("\r\n")
                    append("Content-Disposition: form-data; name=\"device_id\"\r\n\r\n")
                    append(devId).append("\r\n")
                    append("--").append(boundary).append("\r\n")
                    append("Content-Disposition: form-data; name=\"device_name\"\r\n\r\n")
                    append(devName).append("\r\n")
                    append("--").append(boundary).append("\r\n")
                    append("Content-Disposition: form-data; name=\"file\"; filename=\"").append(safeFilename).append("\"\r\n")
                    append("Content-Type: ").append(resolvedMime).append("\r\n\r\n")
                }.toByteArray(Charsets.UTF_8)
                val suffix = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
                val contentLength = prefix.size.toLong() + totalBytes + suffix.size.toLong()

                val streamBuf = ByteArray(65536)
                for (baseUrl in candidates) {
                    val opened2 = try {
                        appCtx.contentResolver.openInputStream(uri)
                    } catch (_: SecurityException) {
                        null
                    }
                    if (opened2 == null) {
                        break
                    }
                    var conn: HttpURLConnection? = null
                    try {
                        val activeConn = (URL("$baseUrl/api/v1/clipboard/push").openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            connectTimeout = 10000
                            readTimeout = 25000
                            doOutput = true
                            setFixedLengthStreamingMode(contentLength)
                            setRequestProperty("Authorization", "Bearer $token")
                            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                        }
                        conn = activeConn
                        opened2.use { inp ->
                            activeConn.outputStream.use { out ->
                                out.write(prefix)
                                var remaining = totalBytes
                                while (remaining > 0L) {
                                    val toRead = minOf(streamBuf.size.toLong(), remaining).toInt()
                                    val n = inp.read(streamBuf, 0, toRead)
                                    if (n <= 0) break
                                    out.write(streamBuf, 0, n)
                                    remaining -= n
                                }
                                out.write(suffix)
                                out.flush()
                            }
                        }
                        val code = activeConn.responseCode
                        ok = code in 200..299
                        if (ok) {
                            prefs.edit().putString(KEY_LAST_SENT_IMAGE_HASH, digest).apply()
                            break
                        }
                        if (code in 400..499 && code != 429) {
                            break
                        }
                    } catch (_: Exception) {
                        try { opened2.close() } catch (_: Exception) {}
                    } finally {
                        conn?.disconnect()
                    }
                }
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
        force: Boolean = false,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        if (!force && (!isSendImageEnabled(context) || isSyncPaused(context) || isProtectedAppActive())) {
            onDone?.invoke(false)
            return
        }
        if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) {
            onDone?.invoke(false)
            return
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val digest = try { sha256Hex(bytes) } catch (_: Exception) { "" }
        if (!force && digest.isNotEmpty()) {
            val lastHash = prefs.getString(KEY_LAST_SENT_IMAGE_HASH, "") ?: ""
            val lastRecv = prefs.getString(KEY_LAST_RECEIVED_IMAGE_HASH, "") ?: ""
            if (digest == lastHash || digest == lastRecv) {
                onDone?.invoke(false)
                return
            }
        }
        val candidates = getCandidateBackendUrls(context)
        val token = getAuthToken(context)
        if (candidates.isEmpty() || token.isEmpty()) {
            onDone?.invoke(false)
            return
        }
        val devId = getDeviceId(context)
        val devName = getDeviceName()

        executor.execute {
            var ok = false
            for (baseUrl in candidates) {
                var conn: HttpURLConnection? = null
                try {
                    val boundary = "----MyServerBoundary${UUID.randomUUID().toString().replace("-", "")}"
                    conn = (URL("$baseUrl/api/v1/clipboard/push").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 10000
                        readTimeout = 20000
                        doOutput = true
                        setRequestProperty("Authorization", "Bearer $token")
                        setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                    }
                    DataOutputStream(conn.outputStream).use { out ->
                        out.writeBytes("--$boundary\r\n")
                        out.writeBytes("Content-Disposition: form-data; name=\"device_id\"\r\n\r\n")
                        out.writeBytes("$devId\r\n")
                        out.writeBytes("--$boundary\r\n")
                        out.writeBytes("Content-Disposition: form-data; name=\"device_name\"\r\n\r\n")
                        out.write(devName.toByteArray(Charsets.UTF_8))
                        out.writeBytes("\r\n")
                        out.writeBytes("--$boundary\r\n")
                        out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"$filename\"\r\n")
                        out.writeBytes("Content-Type: $mimeType\r\n\r\n")
                        out.write(bytes)
                        out.writeBytes("\r\n--$boundary--\r\n")
                        out.flush()
                    }
                    val code = conn.responseCode
                    ok = code in 200..299
                    if (ok) {
                        if (digest.isNotEmpty()) {
                            prefs.edit().putString(KEY_LAST_SENT_IMAGE_HASH, digest).apply()
                        }
                        break
                    }
                    if (code in 400..499 && code != 429) {
                        break
                    }
                } catch (_: Exception) {
                } finally {
                    conn?.disconnect()
                }
            }
            onDone?.invoke(ok)
        }
    }
}
