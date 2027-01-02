package com.algithaproject.myserver.android

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-process allowlist for FileProvider URIs intentionally created by My-Server's own
 * Share Sheet actions so "Share to My-Server" and Clipboard Quick Send work without
 * allowing external apps to pass arbitrary internal FileProvider URIs.
 */
internal object SelfShareUriGuard {
    private const val TTL_MS = 10L * 60L * 1000L
    private const val MAX_ENTRIES = 64
    private val allowedUris = ConcurrentHashMap<String, Long>()

    fun authorize(uri: Uri) {
        val now = SystemClock.elapsedRealtime()
        allowedUris.entries.removeIf { now > it.value }
        if (allowedUris.size >= MAX_ENTRIES) {
            val oldest = allowedUris.entries.minByOrNull { it.value }?.key
            if (oldest != null) {
                allowedUris.remove(oldest)
            }
        }
        allowedUris[uri.toString()] = now + TTL_MS
    }

    fun isAuthorizedSelfUri(context: Context, uri: Uri): Boolean {
        if (!"content".equals(uri.scheme, ignoreCase = true)) return false
        val expectedAuth = "${context.packageName}.myserverfileprovider"
        if (!uri.authority.equals(expectedAuth, ignoreCase = true)) return false
        val key = uri.toString()
        val exp = allowedUris[key] ?: return false
        if (SystemClock.elapsedRealtime() > exp) {
            allowedUris.remove(key)
            return false
        }
        return true
    }
}

/**
 * Universal Share Sheet target ("Share to MyServer") accepting ACTION_SEND and
 * ACTION_SEND_MULTIPLE for any MIME type so users can upload local phone files
 * straight to a connected Desktop PC (or Server Storage) from any Android app.
 */
class ShareToMyServerActivity : Activity() {

    companion object {
        private const val CHUNK_SIZE_BYTES = 4 * 1024 * 1024
        private const val DIRECT_UPLOAD_MAX_BYTES = 10L * 1024L * 1024L
    }

    private data class SharedPayloadItem(
        val uri: Uri?,
        val inlineBytes: ByteArray?,
        val fileName: String,
        val sizeBytes: Long
    )

    private data class DesktopTarget(
        val deviceId: String,
        val deviceName: String,
        val ownerUsername: String,
        val isOwnAccount: Boolean
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)
    private val sharedItems = mutableListOf<SharedPayloadItem>()

    private lateinit var subtitleView: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var progressWrap: LinearLayout
    private lateinit var progressStatus: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var cancelUploadBtn: TextView
    private var isDarkMode: Boolean = false

    private fun pal(lightHex: String, darkHex: String): Int =
        Color.parseColor(if (isDarkMode) darkHex else lightHex)

    private fun colCard(): Int = pal("#FFFFFF", "#16191B")
    private fun colCardAlt(): Int = pal("#F6F7F8", "#1F2326")
    private fun colAccentCard(): Int = pal("#E2F1C5", "#243310")
    private fun colAccentInk(): Int = pal("#162109", "#EEF8D8")
    private fun colBrandGreen(): Int = pal("#4E7A12", "#A6D957")
    private fun colOnPrimary(): Int = pal("#FFFFFF", "#111D04")
    private fun colInk(): Int = pal("#141619", "#F4F6F8")
    private fun colInkMuted(): Int = pal("#5C635E", "#9BA3AB")
    private fun colHairline(): Int = if (isDarkMode) Color.parseColor("#292E32") else Color.argb(18, 20, 22, 25)
    private fun colDangerBg(): Int = pal("#FEE2E2", "#2C1617")
    private fun colDangerInk(): Int = pal("#B91C1C", "#FCA5A5")

    private var activeBackendUrl: String = ""
    private var authToken: String = ""
    private var uploadDestPath: String = ""
    private var isUploading: Boolean = false

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return "Unknown size"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format("%.1f GB", bytes / gb)
            bytes >= mb -> String.format("%.1f MB", bytes / mb)
            bytes >= kb -> String.format("%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        authToken = ClipboardSyncClient.getAuthToken(this).trim()
        val candidates = ClipboardSyncClient.getCandidateBackendUrls(this)
        if (authToken.isEmpty() || candidates.isEmpty()) {
            Toast.makeText(
                applicationContext,
                "Please open MyServer and sign in to a server first.",
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }

        extractSharedItems(intent)
        if (sharedItems.isEmpty()) {
            Toast.makeText(applicationContext, "No shareable file found.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        buildUi()
        loadTargetsAndFolders(candidates)
    }

    private fun getParcelableStreamUri(inIntent: Intent): Uri? {
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            inIntent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            inIntent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
    }

    private fun getParcelableStreamUriList(inIntent: Intent): List<Uri> {
        @Suppress("DEPRECATION")
        val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            inIntent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            inIntent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
        }
        return list?.filterNotNull() ?: emptyList()
    }

    private fun isAllowedExternalContentUri(uri: Uri): Boolean {
        if (!"content".equals(uri.scheme, ignoreCase = true)) return false
        val auth = uri.authority?.lowercase(Locale.ROOT).orEmpty()
        val ownPkg = packageName.lowercase(Locale.ROOT)
        if (auth.isEmpty()) return false
        if (auth == ownPkg || auth.startsWith("$ownPkg.")) {
            return SelfShareUriGuard.isAuthorizedSelfUri(this, uri)
        }
        return true
    }

    private fun resolveUriMeta(uri: Uri, fallbackMime: String?): SharedPayloadItem? {
        if (!isAllowedExternalContentUri(uri)) return null
        var name = ""
        var size = -1L
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nIdx >= 0) name = (c.getString(nIdx) ?: "").trim()
                    if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
                }
            }
        } catch (_: Exception) {
        }
        if (name.isEmpty()) {
            name = uri.lastPathSegment?.substringAfterLast('/')?.trim().orEmpty()
        }
        if (name.isEmpty()) {
            name = "shared_${System.currentTimeMillis()}"
        }
        name = name.replace(Regex("[\\x00-\\x1F/:*?\"<>|]"), "_").trim().ifEmpty { "shared_file" }
        if (!name.contains('.')) {
            val mime = try { contentResolver.getType(uri) ?: fallbackMime } catch (_: Exception) { fallbackMime }
            val ext = if (!mime.isNullOrBlank()) MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) else null
            if (!ext.isNullOrBlank()) name = "$name.$ext"
        }
        return SharedPayloadItem(uri = uri, inlineBytes = null, fileName = name, sizeBytes = size)
    }

    private fun extractSharedItems(inIntent: Intent?) {
        sharedItems.clear()
        if (inIntent == null) return
        val action = inIntent.action
        val mime = inIntent.type
        if (action == Intent.ACTION_SEND_MULTIPLE) {
            for (u in getParcelableStreamUriList(inIntent)) {
                resolveUriMeta(u, mime)?.let { sharedItems.add(it) }
            }
            if (sharedItems.isEmpty() && inIntent.clipData != null) {
                val cd = inIntent.clipData!!
                for (i in 0 until cd.itemCount) {
                    cd.getItemAt(i)?.uri?.let { u ->
                        resolveUriMeta(u, mime)?.let { sharedItems.add(it) }
                    }
                }
            }
        } else if (action == Intent.ACTION_SEND) {
            val streamUri = getParcelableStreamUri(inIntent)
                ?: inIntent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            if (streamUri != null) {
                resolveUriMeta(streamUri, mime)?.let { sharedItems.add(it) }
            } else {
                val txt = inIntent.getStringExtra(Intent.EXTRA_TEXT)?.trim() ?: ""
                if (txt.isNotEmpty()) {
                    val bytes = txt.toByteArray(Charsets.UTF_8)
                    val subj = inIntent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
                        .replace(Regex("[\\x00-\\x1F/:*?\"<>|]"), "_")
                        .take(40)
                    val fname = if (subj.isNotEmpty()) "$subj.txt" else "shared_note_${System.currentTimeMillis() / 1000L}.txt"
                    sharedItems.add(SharedPayloadItem(uri = null, inlineBytes = bytes, fileName = fname, sizeBytes = bytes.size.toLong()))
                }
            }
        }
    }

    private fun buildUi() {
        val uiMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        isDarkMode = (uiMode == Configuration.UI_MODE_NIGHT_YES)

        val backdrop = FrameLayout(this).apply {
            setBackgroundColor(if (isDarkMode) Color.argb(175, 0, 0, 0) else Color.argb(115, 15, 23, 42))
            setOnClickListener {
                if (!isUploading) finish()
            }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = GradientDrawable().apply {
                setColor(colCard())
                cornerRadius = dp(24).toFloat()
                if (isDarkMode) {
                    setStroke(dp(1), colHairline())
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                elevation = dp(10).toFloat()
            }
            isClickable = true
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleView = TextView(this).apply {
            text = "Share to My-Server"
            setTextColor(colInk())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val totalBytes = sharedItems.sumOf { if (it.sizeBytes > 0L) it.sizeBytes else 0L }
        val summaryText = if (sharedItems.size == 1) {
            val it = sharedItems[0]
            if (it.sizeBytes > 0L) "${it.fileName} (${formatSize(it.sizeBytes)})" else it.fileName
        } else {
            val szPart = if (totalBytes > 0L) " (${formatSize(totalBytes)})" else ""
            "${sharedItems.size} files selected$szPart"
        }
        subtitleView = TextView(this).apply {
            text = summaryText
            setTextColor(colInkMuted())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(3), 0, 0)
        }
        titleCol.addView(titleView)
        titleCol.addView(subtitleView)
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(12)
        })

        val closeBtn = TextView(this).apply {
            text = "\u2715"
            contentDescription = "Close"
            setTextColor(colInk())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colCardAlt())
            }
            setOnClickListener {
                cancelled.set(true)
                finish()
            }
        }
        headerRow.addView(closeBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
        card.addView(headerRow)

        val divider = View(this).apply {
            setBackgroundColor(colHairline())
        }
        card.addView(
            divider,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(14)
                bottomMargin = dp(10)
            }
        )

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val loadingTxt = TextView(this).apply {
            text = "Finding connected Desktops..."
            setTextColor(colInkMuted())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(4), dp(12), dp(4), dp(12))
        }
        listContainer.addView(loadingTxt)

        val scrollView = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(listContainer)
        }
        card.addView(
            scrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        progressWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, dp(2))
        }
        progressStatus = TextView(this).apply {
            text = "Preparing upload..."
            setTextColor(colInk())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                progressTintList = ColorStateList.valueOf(colBrandGreen())
                progressBackgroundTintList = ColorStateList.valueOf(colCardAlt())
            }
        }
        cancelUploadBtn = TextView(this).apply {
            text = "Cancel Upload"
            setTextColor(colDangerInk())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(44)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(colDangerBg())
                cornerRadius = dp(999).toFloat()
            }
            setOnClickListener {
                cancelled.set(true)
                Toast.makeText(applicationContext, "Cancelled", Toast.LENGTH_SHORT).show()
                finish()
            }
        }
        progressWrap.addView(progressStatus)
        progressWrap.addView(
            progressBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
                bottomMargin = dp(14)
            }
        )
        progressWrap.addView(
            cancelUploadBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        card.addView(progressWrap)

        val cardLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ).apply {
            marginStart = dp(18)
            marginEnd = dp(18)
            topMargin = dp(24)
            bottomMargin = dp(24)
        }
        backdrop.addView(card, cardLp)
        setContentView(backdrop)
    }

    private fun makeSectionHeader(label: String): TextView {
        return TextView(this).apply {
            text = label.uppercase()
            setTextColor(colInkMuted())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.04f
            setPadding(dp(4), dp(10), dp(4), dp(6))
        }
    }

    private fun makeActionCard(
        title: String,
        subtitle: String,
        accent: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(58)
            setPadding(dp(14), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                setColor(if (accent) colAccentCard() else colCardAlt())
                cornerRadius = dp(16).toFloat()
            }
            val textCol = LinearLayout(this@ShareToMyServerActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            val tvTitle = TextView(this@ShareToMyServerActivity).apply {
                text = title
                setTextColor(if (accent) colAccentInk() else colInk())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvSub = TextView(this@ShareToMyServerActivity).apply {
                text = subtitle
                setTextColor(if (accent) colAccentInk() else colInkMuted())
                alpha = if (accent) 0.82f else 1f
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            }
            textCol.addView(tvTitle)
            textCol.addView(tvSub)
            addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val badge = TextView(this@ShareToMyServerActivity).apply {
                text = "Send"
                setTextColor(if (accent) colOnPrimary() else colInk())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(34)
                setPadding(dp(14), dp(7), dp(14), dp(7))
                background = GradientDrawable().apply {
                    setColor(if (accent) colBrandGreen() else colCard())
                    cornerRadius = dp(999).toFloat()
                }
            }
            addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(10)
            })
            setOnClickListener { onClick() }
        }
    }

    private fun httpGetJson(urlStr: String, timeoutMs: Int): JSONObject {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = 8000
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer $authToken")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream != null) BufferedReader(InputStreamReader(stream)).use { it.readText() } else "{}"
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            return JSONObject(body)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun resolveUploadFolder(baseUrl: String): String {
        try {
            val disksObj = httpGetJson("$baseUrl/api/v1/storage/disks", 6000)
            val disks = disksObj.optJSONArray("disks") ?: JSONArray()
            for (i in 0 until disks.length()) {
                val d = disks.optJSONObject(i) ?: continue
                if (!d.optBoolean("is_accessible", true)) continue
                val rel = d.optString("relative_path", "").trim().trim('/')
                return if (rel.isEmpty()) "MyServer Shares" else "$rel/MyServer Shares"
            }
        } catch (_: Exception) {
        }
        try {
            val meObj = httpGetJson("$baseUrl/api/v1/auth/me", 5000)
            val uname = meObj.optString("username", "").trim()
            if (uname.isNotEmpty()) return "PC_Backups/$uname/MyServer Shares"
        } catch (_: Exception) {
        }
        return "MyServer Shares"
    }

    private fun loadTargetsAndFolders(candidates: List<String>) {
        Thread {
            var resolvedUrl = ""
            var targetsRoot: JSONObject? = null
            for (idx in candidates.indices) {
                val cand = candidates[idx]
                val timeoutMs = if (idx == 0 && candidates.size > 1) 2800 else 7500
                try {
                    val obj = httpGetJson("$cand/api/v1/storage/desktop-targets?include_cross_account=1", timeoutMs)
                    resolvedUrl = cand
                    targetsRoot = obj
                    break
                } catch (_: Exception) {
                }
            }

            if (resolvedUrl.isEmpty() || targetsRoot == null) {
                mainHandler.post {
                    listContainer.removeAllViews()
                    listContainer.addView(
                        TextView(this).apply {
                            text = "Could not reach MyServer backend. Check your connection and try again."
                            setTextColor(Color.parseColor("#FCA5A5"))
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                            setPadding(dp(4), dp(8), dp(4), dp(8))
                        }
                    )
                }
                return@Thread
            }

            activeBackendUrl = resolvedUrl
            uploadDestPath = resolveUploadFolder(resolvedUrl)

            val ownDevices = mutableListOf<DesktopTarget>()
            val otherDevices = mutableListOf<DesktopTarget>()

            val ownArr = targetsRoot.optJSONArray("own_devices")
            val otherArr = targetsRoot.optJSONArray("other_accounts")
            if (ownArr != null || otherArr != null) {
                if (ownArr != null) {
                    for (i in 0 until ownArr.length()) {
                        val o = ownArr.optJSONObject(i) ?: continue
                        val id = o.optString("device_id", "").trim()
                        val nm = o.optString("device_name", id).trim().ifEmpty { id }
                        if (id.isNotEmpty()) ownDevices.add(DesktopTarget(id, nm, "", true))
                    }
                }
                if (otherArr != null) {
                    for (i in 0 until otherArr.length()) {
                        val acc = otherArr.optJSONObject(i) ?: continue
                        val uname = acc.optString("username", "").trim()
                        val devs = acc.optJSONArray("devices") ?: continue
                        for (j in 0 until devs.length()) {
                            val d = devs.optJSONObject(j) ?: continue
                            val did = d.optString("device_id", "").trim()
                            val dnm = d.optString("device_name", did).trim().ifEmpty { did }
                            if (did.isNotEmpty() && uname.isNotEmpty()) {
                                otherDevices.add(DesktopTarget(did, dnm, uname, false))
                            }
                        }
                    }
                }
            } else {
                val arr = targetsRoot.optJSONArray("targets") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("device_id", "").trim()
                    val nm = o.optString("device_name", id).trim().ifEmpty { id }
                    val owner = o.optString("owner_username", "").trim()
                    val isOwn = o.optBoolean("is_own_account", true)
                    if (id.isNotEmpty()) {
                        if (isOwn) ownDevices.add(DesktopTarget(id, nm, owner, true))
                        else if (owner.isNotEmpty()) otherDevices.add(DesktopTarget(id, nm, owner, false))
                    }
                }
            }

            mainHandler.post {
                renderTargetChoices(ownDevices, otherDevices)
            }
        }.start()
    }

    private fun renderTargetChoices(ownDevices: List<DesktopTarget>, otherDevices: List<DesktopTarget>) {
        listContainer.removeAllViews()
        val gap = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }

        if (ownDevices.isNotEmpty()) {
            listContainer.addView(makeSectionHeader("Send to Desktop Local Folder"))
            for (d in ownDevices) {
                listContainer.addView(
                    makeActionCard(
                        title = d.deviceName,
                        subtitle = "Save to Desktop My-Server Share folder",
                        accent = true
                    ) { startShareTransfer(d) },
                    gap
                )
            }
        }

        if (otherDevices.isNotEmpty()) {
            listContainer.addView(makeSectionHeader("Send to Another Account (Approval Required)"))
            for (d in otherDevices) {
                listContainer.addView(
                    makeActionCard(
                        title = d.deviceName,
                        subtitle = "@${d.ownerUsername}",
                        accent = false
                    ) {
                        AlertDialog.Builder(this)
                            .setTitle("Send to @${d.ownerUsername}?")
                            .setMessage("Send ${sharedItems.size} file(s) to the My-Server Share folder on ${d.deviceName}? The recipient has 60 seconds to accept.")
                            .setPositiveButton("Send") { dlg, _ ->
                                dlg.dismiss()
                                startShareTransfer(d)
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    },
                    gap
                )
            }
        }

        listContainer.addView(makeSectionHeader("Server Storage"))
        listContainer.addView(
            makeActionCard(
                title = "Save to Server Storage",
                subtitle = "Folder: ${uploadDestPath.ifEmpty { "My-Server Shares" }}",
                accent = ownDevices.isEmpty()
            ) { startShareTransfer(null) },
            gap
        )
    }

    private fun startShareTransfer(target: DesktopTarget?) {
        if (isUploading) return
        isUploading = true
        listContainer.visibility = View.GONE
        progressWrap.visibility = View.VISIBLE
        progressBar.progress = 0

        Thread {
            val totalFiles = sharedItems.size
            var sentCount = 0
            var pendingApproval = false
            var lastError = ""
            val sendToDesktopLocal = target != null

            for (idx in sharedItems.indices) {
                if (cancelled.get()) break
                val item = sharedItems[idx]
                mainHandler.post {
                    progressStatus.text = if (sendToDesktopLocal) {
                        "Preparing ${idx + 1}/$totalFiles: ${item.fileName}"
                    } else {
                        "Uploading ${idx + 1}/$totalFiles: ${item.fileName}"
                    }
                }
                try {
                    val resultTokenOrPath = uploadItemPayload(item, useRelay = sendToDesktopLocal) { pct ->
                        val overall = (((idx * 100) + pct) / totalFiles).coerceIn(0, 100)
                        mainHandler.post { progressBar.progress = overall }
                    }
                    if (cancelled.get()) break
                    if (target != null) {
                        if (resultTokenOrPath.isEmpty()) {
                            throw IllegalStateException("Relay staging returned empty token")
                        }
                        mainHandler.post {
                            progressStatus.text = "Sending to ${target.deviceName}..."
                        }
                        val resp = triggerShareToDesktop(resultTokenOrPath, target)
                        if (resp.optBoolean("pending_approval", false)) {
                            pendingApproval = true
                        }
                    }
                    sentCount++
                } catch (e: Exception) {
                    lastError = e.message ?: "Upload failed"
                }
            }

            mainHandler.post {
                if (cancelled.get()) {
                    finish()
                    return@post
                }
                val msg = when {
                    sentCount == 0 -> "Share failed: ${lastError.ifEmpty { "Could not send files" }}"
                    target == null -> "Saved $sentCount file(s) to $uploadDestPath"
                    pendingApproval -> "Waiting for ${target.deviceName} to accept ($sentCount file(s))..."
                    else -> "Sent $sentCount file(s) to My-Server Share on ${target.deviceName}"
                }
                Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
                finish()
            }
        }.start()
    }

    private fun uploadItemPayload(
        item: SharedPayloadItem,
        useRelay: Boolean,
        onProgress: (Int) -> Unit
    ): String {
        val inline = item.inlineBytes
        if (inline != null) {
            inline.inputStream().use { ins ->
                return uploadSingleDirect(ins, inline.size.toLong(), item.fileName, useRelay, onProgress)
            }
        }
        val uri = item.uri ?: throw IllegalStateException("Missing URI")
        var knownSize = item.sizeBytes
        var tempCopy: File? = null
        try {
            if (knownSize <= 0L) {
                val tmpDir = File(cacheDir, "share_tmp").apply { mkdirs() }
                val tmpOut = File(tmpDir, "share_${UUID.randomUUID().toString().replace("-", "")}")
                contentResolver.openInputStream(uri)?.use { ins ->
                    FileOutputStream(tmpOut).use { out ->
                        ins.copyTo(out, 65536)
                    }
                } ?: throw IllegalStateException("Cannot read shared file")
                tempCopy = tmpOut
                knownSize = tmpOut.length()
            }

            if (knownSize <= DIRECT_UPLOAD_MAX_BYTES) {
                val ins = tempCopy?.let { FileInputStream(it) } ?: contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot read shared file")
                ins.use {
                    return uploadSingleDirect(it, knownSize, item.fileName, useRelay, onProgress)
                }
            }

            val totalChunks = maxOf(1, ((knownSize + CHUNK_SIZE_BYTES - 1L) / CHUNK_SIZE_BYTES).toInt())
            val uploadId = "mob_" + UUID.randomUUID().toString().replace("-", "").take(24)
            val buffer = ByteArray(65536)
            val ins = tempCopy?.let { FileInputStream(it) } ?: contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot read shared file")

            var totalSent = 0L
            ins.use { input ->
                for (chunkIdx in 0 until totalChunks) {
                    if (cancelled.get()) throw IllegalStateException("Cancelled")
                    val partFile = File(cacheDir, "part_$chunkIdx.tmp")
                    var chunkLen = 0L
                    try {
                        FileOutputStream(partFile).use { pfOut ->
                            while (chunkLen < CHUNK_SIZE_BYTES) {
                                val toRead = minOf(buffer.size.toLong(), CHUNK_SIZE_BYTES - chunkLen).toInt()
                                val n = input.read(buffer, 0, toRead)
                                if (n <= 0) break
                                pfOut.write(buffer, 0, n)
                                chunkLen += n
                            }
                        }
                        uploadChunk(uploadId, chunkIdx, totalChunks, item.fileName, partFile, useRelay)
                        totalSent += chunkLen
                        onProgress(((totalSent * 95L) / maxOf(1L, knownSize)).toInt().coerceIn(0, 95))
                    } finally {
                        try { partFile.delete() } catch (_: Exception) {}
                    }
                }
            }

            val encUid = URLEncoder.encode(uploadId, "UTF-8")
            val encName = URLEncoder.encode(item.fileName, "UTF-8")
            val commitUrl = if (useRelay) {
                "$activeBackendUrl/api/v1/storage/share-relay/upload-commit?upload_id=$encUid&filename=$encName&total_chunks=$totalChunks"
            } else {
                val encPath = URLEncoder.encode(uploadDestPath, "UTF-8")
                "$activeBackendUrl/api/v1/storage/upload-commit?upload_id=$encUid&path=$encPath&filename=$encName&total_chunks=$totalChunks"
            }
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(commitUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 30000
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $authToken")
                    setFixedLengthStreamingMode(0)
                }
                val code = conn.responseCode
                val errOrIn = if (code in 200..299) conn.inputStream else conn.errorStream
                val respBody = if (errOrIn != null) BufferedReader(InputStreamReader(errOrIn)).use { it.readText() } else "{}"
                if (code !in 200..299) throw IllegalStateException("Commit failed HTTP $code")
                onProgress(100)
                val obj = JSONObject(respBody)
                return if (useRelay) {
                    obj.optString("relay_id", "")
                } else {
                    obj.optString("relative_path", "").ifEmpty { "$uploadDestPath/${item.fileName}" }
                }
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        } finally {
            try { tempCopy?.delete() } catch (_: Exception) {}
        }
    }

    private fun uploadSingleDirect(
        input: InputStream,
        knownSize: Long,
        fileName: String,
        useRelay: Boolean,
        onProgress: (Int) -> Unit
    ): String {
        val boundary = "----MyServerShare${UUID.randomUUID().toString().replace("-", "")}"
        val encName = URLEncoder.encode(fileName, "UTF-8")
        val url = if (useRelay) {
            URL("$activeBackendUrl/api/v1/storage/share-relay/upload?filename=$encName")
        } else {
            val encPath = URLEncoder.encode(uploadDestPath, "UTF-8")
            URL("$activeBackendUrl/api/v1/storage/upload?path=$encPath")
        }
        val safeFileName = fileName.replace("\"", "_")
        val headBytes = (
            "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"file\"; filename=\"$safeFileName\"\r\n" +
                "Content-Type: application/octet-stream\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        val tailBytes = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)

        var conn: HttpURLConnection? = null
        try {
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 45000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Authorization", "Bearer $authToken")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                if (knownSize >= 0L) {
                    setFixedLengthStreamingMode(headBytes.size.toLong() + knownSize + tailBytes.size.toLong())
                } else {
                    setChunkedStreamingMode(65536)
                }
            }
            DataOutputStream(conn.outputStream).use { out ->
                out.write(headBytes)
                val buf = ByteArray(65536)
                var sent = 0L
                while (true) {
                    if (cancelled.get()) throw IllegalStateException("Cancelled")
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    sent += n
                    if (knownSize > 0L) {
                        onProgress(((sent * 100L) / knownSize).toInt().coerceIn(0, 100))
                    }
                }
                out.write(tailBytes)
                out.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream != null) BufferedReader(InputStreamReader(stream)).use { it.readText() } else "{}"
            if (code !in 200..299) throw IllegalStateException("Upload failed HTTP $code")
            val obj = JSONObject(body)
            return if (useRelay) {
                obj.optString("relay_id", "")
            } else {
                obj.optString("relative_path", "").ifEmpty { "$uploadDestPath/$fileName" }
            }
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun uploadChunk(
        uploadId: String,
        chunkIdx: Int,
        totalChunks: Int,
        fileName: String,
        chunkFile: File,
        useRelay: Boolean
    ) {
        val boundary = "----MyServerChunk${UUID.randomUUID().toString().replace("-", "")}"
        val sb = StringBuilder()
        fun addField(k: String, v: String) {
            sb.append("--").append(boundary).append("\r\n")
            sb.append("Content-Disposition: form-data; name=\"").append(k).append("\"\r\n\r\n")
            sb.append(v).append("\r\n")
        }
        addField("upload_id", uploadId)
        addField("chunk_index", chunkIdx.toString())
        addField("total_chunks", totalChunks.toString())
        val safeFileName = fileName.replace("\"", "_")
        sb.append("--").append(boundary).append("\r\n")
        sb.append("Content-Disposition: form-data; name=\"file\"; filename=\"")
            .append(safeFileName).append("\"\r\n")
        sb.append("Content-Type: application/octet-stream\r\n\r\n")

        val headBytes = sb.toString().toByteArray(Charsets.UTF_8)
        val tailBytes = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val chunkEndpoint = if (useRelay) {
            "$activeBackendUrl/api/v1/storage/share-relay/upload-chunk"
        } else {
            "$activeBackendUrl/api/v1/storage/upload-chunk"
        }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(chunkEndpoint).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 45000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Authorization", "Bearer $authToken")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                setFixedLengthStreamingMode(headBytes.size.toLong() + chunkFile.length() + tailBytes.size.toLong())
            }
            DataOutputStream(conn.outputStream).use { out ->
                out.write(headBytes)
                FileInputStream(chunkFile).use { fin ->
                    val buf = ByteArray(65536)
                    while (true) {
                        if (cancelled.get()) throw IllegalStateException("Cancelled")
                        val n = fin.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
                out.write(tailBytes)
                out.flush()
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Chunk $chunkIdx failed HTTP $code")
            }
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun triggerShareToDesktop(relayId: String, target: DesktopTarget): JSONObject {
        val payload = JSONObject().apply {
            put("relay_id", relayId)
            put("device_id", target.deviceId)
            if (!target.isOwnAccount && target.ownerUsername.isNotEmpty()) {
                put("target_username", target.ownerUsername)
            }
        }.toString().toByteArray(Charsets.UTF_8)

        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$activeBackendUrl/api/v1/storage/share-to-desktop").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 15000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Authorization", "Bearer $authToken")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setFixedLengthStreamingMode(payload.size)
                outputStream.use { it.write(payload) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = if (stream != null) BufferedReader(InputStreamReader(stream)).use { it.readText() } else "{}"
            if (code !in 200..299) throw IllegalStateException("Desktop transfer HTTP $code")
            return JSONObject(body)
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        cancelled.set(true)
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
