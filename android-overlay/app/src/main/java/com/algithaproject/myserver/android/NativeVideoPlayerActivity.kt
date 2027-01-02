package com.algithaproject.myserver.android

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.TextUtils
import android.util.Rational
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

@OptIn(UnstableApi::class)
class NativeVideoPlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_BACKEND_ORIGIN = "backend_origin"
        const val EXTRA_AUTH_TOKEN = "auth_token"
        const val EXTRA_PLAYLIST_JSON = "playlist_json"
        const val EXTRA_START_INDEX = "start_index"
        const val EXTRA_SESSION_ID = "session_id"
        private const val RESUME_PREFS = "myserver_video_resume"
        private const val SUB_PREFS = "myserver_video_sub_prefs"
        private const val PREF_SUB_ENABLED = "sub_enabled"
        private const val PREF_SUB_LANG = "sub_preferred_lang"
        private const val PREF_SUB_SIZE_IDX = "sub_size_idx"
        private const val PREF_SUB_STYLE_IDX = "sub_style_idx"
        private const val PREF_LOOP_ENABLED = "loop_enabled"
        private val SUBTITLE_EXTS = setOf(".srt", ".vtt", ".ass", ".ssa", ".ttml", ".dfxp", ".tx3g")
    }

    private data class VideoEntry(val name: String, val relativePath: String)

    private var backendOrigin: String = ""
    private var authToken: String = ""
    private var sessionId: String = ""
    private var entrySourceRect: ViewerSourceRect? = null
    private val items = mutableListOf<MediaViewerItem>()
    private var currentIndex: Int = 0
    private var player: ExoPlayer? = null
    private var isFirstPageSelection = true
    private var closedNotified = false
    private var isFinishingAnimated = false
    private var pendingVideoBindRunnable: Runnable? = null

    private lateinit var rootFrame: FrameLayout
    private lateinit var viewPager: ViewPager2
    private lateinit var pagerAdapter: UnifiedMediaPagerAdapter
    private lateinit var playerView: PlayerView
    private lateinit var videoGestureOverlay: View
    private lateinit var controlsOverlay: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var photoBottomBar: LinearLayout
    private lateinit var filmstripRecycler: RecyclerView
    private lateinit var filmstripAdapter: FilmstripAdapter
    private lateinit var photoActionDock: LinearLayout
    private lateinit var photoShareBtn: ImageButton
    private lateinit var photoDownloadBtn: ImageButton
    private lateinit var photoInfoBtn: ImageButton
    private lateinit var photoDesktopBtn: ImageButton
    private lateinit var photoDeleteBtn: ImageButton
    private lateinit var infoSheetBackdrop: FrameLayout
    private lateinit var infoSheetCard: LinearLayout
    private lateinit var infoSheetBody: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var counterPill: TextView
    private val dotoTypeface: Typeface by lazy {
        try {
            androidx.core.content.res.ResourcesCompat.getFont(this, R.font.doto)
                ?: Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        } catch (_: Throwable) {
            Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
    }
    private lateinit var subtitleBtn: ImageButton
    private lateinit var moreBtn: ImageButton
    private lateinit var moreMenuScroll: ScrollView
    private lateinit var moreMenuPill: LinearLayout
    private lateinit var subtitleMenuLabel: TextView
    private lateinit var subtitleSheetBackdrop: FrameLayout
    private lateinit var subtitleSheetCard: LinearLayout
    private lateinit var subtitleMasterToggleBtn: TextView
    private lateinit var subtitleTrackListContainer: LinearLayout
    private val subSizeButtons = mutableListOf<TextView>()
    private val subStyleButtons = mutableListOf<TextView>()
    private lateinit var audioMenuLabel: TextView
    private lateinit var speedMenuLabel: TextView
    private lateinit var loopMenuLabel: TextView
    private lateinit var desktopMenuRow: LinearLayout
    private lateinit var backBtn: ImageButton
    private lateinit var playPauseBtn: ImageButton
    private lateinit var prevBtn: ImageButton
    private lateinit var nextBtn: ImageButton
    private lateinit var rotateBtn: ImageButton
    private lateinit var elapsedView: TextView
    private lateinit var durationView: TextView
    private lateinit var seekBar: MaterialRoundSeekBar
    private lateinit var loadingSpinner: ProgressBar
    private lateinit var hudPill: TextView
    private lateinit var speedBoostPill: TextView
    private lateinit var seekHudLayout: LinearLayout
    private lateinit var seekHudIcon: ImageView
    private lateinit var seekHudText: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var controlsVisible = true
    private var moreMenuVisible = false
    private var subtitleSheetVisible = false
    private var infoSheetVisible = false
    private var deleteArmedPath = ""
    private var deleteArmedUntilMs = 0L
    private var isScrubbing = false
    private var currentSpeed = 1.0f
    private var isSpeedBoostActive = false
    private var speedBeforeBoost = 1.0f
    private var isLoopEnabled = false
    private var isLandscapeLocked = false
    private var insetStartPx = 0
    private var insetEndPx = 0
    private var insetTopPx = 0
    private var insetBottomPx = 0
    private var resumedOnceForTrack = false
    private var cumulativeSeekDeltaMs = 0L
    private var lastSeekDir = 0

    // Prevents seekbar UI from briefly flashing back to 0:00 while MKV/HTTP streams buffer after a seek
    private var seekGuardUntilMs = 0L
    private var seekTargetMs = -1L

    private var currentStreamUrl = ""
    private val externalSubtitles = mutableListOf<MediaItem.SubtitleConfiguration>()
    private var pendingSelectExternalSubtitle = false
    private var subtitlePrefEnabled = true
    private var preferredSubLang = ""
    private var subSizeIdx = 1
    private var subStyleIdx = 0
    private var autoSelectedTrackOnceForVideo = false
    private var autoAttachedSidecarOnceForVideo = false
    private var folderSubtitlesLoading = false
    private val folderSubtitleEntries = mutableListOf<VideoEntry>()
    private var attachedSidecarRelPath = ""

    private val subtitlePickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
            val displayName = resolveDocumentDisplayName(uri)
            val mime = guessSubtitleMimeType(displayName)
            if (mime == null) {
                Toast.makeText(
                    applicationContext,
                    "Select a valid subtitle file (.srt, .vtt, .ass, .ssa)",
                    Toast.LENGTH_SHORT
                ).show()
                return@registerForActivityResult
            }
            attachExternalSubtitle(uri, displayName, mime)
        }

    private val hideControlsRunnable = Runnable {
        if (player?.isPlaying == true && !isScrubbing && !moreMenuVisible && !subtitleSheetVisible) {
            setControlsVisible(false)
        }
    }
    private val hideHudRunnable = Runnable {
        hudPill.visibility = View.GONE
    }
    private val hideSeekHudRunnable = Runnable {
        seekHudLayout.visibility = View.GONE
        cumulativeSeekDeltaMs = 0L
        lastSeekDir = 0
    }
    private val progressTicker = object : Runnable {
        override fun run() {
            updateProgressUi()
            mainHandler.postDelayed(this, 450L)
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    private fun resolveDocumentDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name.trim()
                    }
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "subtitle.srt" } ?: "subtitle.srt"
    }

    private fun guessSubtitleMimeType(filename: String): String? {
        val low = filename.lowercase()
        return when {
            low.endsWith(".srt") -> MimeTypes.APPLICATION_SUBRIP
            low.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            low.endsWith(".ass") || low.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            low.endsWith(".ttml") || low.endsWith(".dfxp") || low.endsWith(".xml") -> MimeTypes.APPLICATION_TTML
            low.endsWith(".tx3g") -> MimeTypes.APPLICATION_TX3G
            else -> null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        sessionId = (intent.getStringExtra(EXTRA_SESSION_ID) ?: "").trim()
        val session = if (sessionId.isNotEmpty()) MediaViewerSessionStore.getSession(sessionId) else null
        if (session != null) {
            backendOrigin = session.backendOrigin
            authToken = session.authToken
            entrySourceRect = session.sourceRect
            items.clear()
            items.addAll(session.items)
            currentIndex = if (items.isEmpty()) 0 else session.startIndex.coerceIn(0, items.size - 1)
        } else {
            backendOrigin = (intent.getStringExtra(EXTRA_BACKEND_ORIGIN) ?: "").trim().trimEnd('/')
            authToken = (intent.getStringExtra(EXTRA_AUTH_TOKEN) ?: "").trim()
            val rawPlaylist = intent.getStringExtra(EXTRA_PLAYLIST_JSON) ?: "[]"
            items.clear()
            items.addAll(MediaViewerSessionStore.parseItemsJson(rawPlaylist, defaultKind = "video"))
            currentIndex = if (items.isEmpty()) 0 else intent.getIntExtra(EXTRA_START_INDEX, 0).coerceIn(0, items.size - 1)
        }
        if (items.isEmpty() || (backendOrigin.isEmpty() && items.none { it.isLocal })) {
            finish()
            return
        }
        loadSubtitlePrefs()

        buildUi()
        enterImmersiveMode()
        initPlayer()
        viewPager.setCurrentItem(currentIndex, false)
        handlePageSelected(currentIndex, isInitial = true)
        rootFrame.alpha = 0f
        rootFrame.scaleX = 0.96f
        rootFrame.scaleY = 0.96f
        rootFrame.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(200L)
            .start()
    }

    private fun animateExitAndFinish() {
        if (isFinishingAnimated) return
        isFinishingAnimated = true
        player?.pause()
        saveResumePosition()
        rootFrame.animate().cancel()
        rootFrame.animate()
            .alpha(0f)
            .scaleX(0.95f)
            .scaleY(0.95f)
            .setDuration(180L)
            .withEndAction {
                finish()
                overridePendingTransition(0, android.R.anim.fade_out)
            }
            .start()
    }

    private fun loadSubtitlePrefs() {
        val prefs = getSharedPreferences(SUB_PREFS, MODE_PRIVATE)
        subtitlePrefEnabled = prefs.getBoolean(PREF_SUB_ENABLED, true)
        preferredSubLang = prefs.getString(PREF_SUB_LANG, "") ?: ""
        subSizeIdx = prefs.getInt(PREF_SUB_SIZE_IDX, 1).coerceIn(0, 3)
        subStyleIdx = prefs.getInt(PREF_SUB_STYLE_IDX, 0).coerceIn(0, 2)
        isLoopEnabled = prefs.getBoolean(PREF_LOOP_ENABLED, false)
    }

    private fun saveSubtitlePrefs() {
        getSharedPreferences(SUB_PREFS, MODE_PRIVATE).edit()
            .putBoolean(PREF_SUB_ENABLED, subtitlePrefEnabled)
            .putString(PREF_SUB_LANG, preferredSubLang)
            .putInt(PREF_SUB_SIZE_IDX, subSizeIdx)
            .putInt(PREF_SUB_STYLE_IDX, subStyleIdx)
            .putBoolean(PREF_LOOP_ENABLED, isLoopEnabled)
            .apply()
    }

    private fun applySubtitleCaptionStyle() {
        val subView = playerView.subtitleView ?: return
        val fractions = floatArrayOf(0.044f, 0.056f, 0.070f, 0.086f)
        val style = when (subStyleIdx) {
            1 -> CaptionStyleCompat(
                Color.WHITE,
                Color.argb(190, 0, 0, 0),
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_NONE,
                Color.TRANSPARENT,
                Typeface.DEFAULT_BOLD
            )
            2 -> CaptionStyleCompat(
                Color.WHITE,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                Color.argb(230, 0, 0, 0),
                Typeface.DEFAULT_BOLD
            )
            else -> CaptionStyleCompat(
                Color.WHITE,
                Color.argb(120, 0, 0, 0),
                Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                Color.BLACK,
                Typeface.DEFAULT_BOLD
            )
        }
        subView.setApplyEmbeddedStyles(true)
        subView.setApplyEmbeddedFontSizes(false)
        subView.setFractionalTextSize(fractions[subSizeIdx.coerceIn(0, fractions.size - 1)])
        subView.setBottomPaddingFraction(0.10f)
        subView.setStyle(style)
    }

    private fun enterImmersiveMode() {
        try {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } catch (_: Exception) {
        }
    }

    private fun makeIconButton(
        resId: Int,
        desc: String,
        sizeDp: Int = 44,
        padDp: Int = 10,
        bgColor: Int = Color.argb(204, 22, 25, 27),
        strokeColor: Int = 0,
        iconTint: Int = Color.parseColor("#F4F6F8"),
        onClick: () -> Unit
    ): ImageButton {
        return ImageButton(this).apply {
            setImageResource(resId)
            imageTintList = ColorStateList.valueOf(iconTint)
            contentDescription = desc
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bgColor)
                if (strokeColor != 0) setStroke(dp(1), strokeColor)
            }
            val px = dp(sizeDp)
            layoutParams = LinearLayout.LayoutParams(px, px)
            setOnClickListener {
                scheduleControlsAutoHide()
                onClick()
            }
        }
    }

    private fun makeMenuRow(
        iconRes: Int,
        initialLabel: String,
        onClick: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val labelView = TextView(this).apply {
            text = initialLabel
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), 0, dp(4), 0)
        }
        val iconView = ImageView(this).apply {
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(12).toFloat()
            }
            addView(iconView, LinearLayout.LayoutParams(dp(19), dp(19)))
            addView(labelView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            setOnClickListener {
                setMoreMenuVisible(false)
                scheduleControlsAutoHide()
                onClick()
            }
        }
        return Pair(row, labelView)
    }

    private fun buildUi() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0D0F10"))
        }

        playerView = try {
            (layoutInflater.inflate(R.layout.vp_texture_player_view, null) as PlayerView).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                keepScreenOn = true
                setBackgroundColor(Color.BLACK)
            }
        } catch (_: Exception) {
            PlayerView(this).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                keepScreenOn = true
                setBackgroundColor(Color.BLACK)
            }
        }
        applySubtitleCaptionStyle()

        videoGestureOverlay = createVideoGestureOverlay()

        pagerAdapter = UnifiedMediaPagerAdapter()
        viewPager = ViewPager2(this).apply {
            orientation = ViewPager2.ORIENTATION_HORIZONTAL
            offscreenPageLimit = 1
            adapter = pagerAdapter
            registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    if (isFirstPageSelection) {
                        isFirstPageSelection = false
                        return
                    }
                    handlePageSelected(position, isInitial = false)
                }
            })
        }
        rootFrame.addView(
            viewPager,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        loadingSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        rootFrame.addView(
            loadingSpinner,
            FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER)
        )

        hudPill = TextView(this).apply {
            setTextColor(Color.parseColor("#F4F6F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.argb(232, 22, 25, 27))
                cornerRadius = dp(999).toFloat()
            }
            visibility = View.GONE
        }
        rootFrame.addView(
            hudPill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        speedBoostPill = TextView(this).apply {
            text = "2x Speed >>"
            setTextColor(Color.parseColor("#111D04"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#A6D957"))
                cornerRadius = dp(999).toFloat()
            }
            visibility = View.GONE
        }
        rootFrame.addView(
            speedBoostPill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(26) }
        )

        seekHudIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_vp_forward)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        seekHudText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, 0, 0)
        }
        seekHudLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.argb(232, 22, 25, 27))
                cornerRadius = dp(999).toFloat()
            }
            addView(seekHudIcon, LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(seekHudText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            visibility = View.GONE
        }
        rootFrame.addView(
            seekHudLayout,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        controlsOverlay = FrameLayout(this)

        // Minimalist Top Bar: Back + full-width Title + (...) Menu Pill Toggle
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = false
            setPadding(dp(16), dp(28), dp(16), dp(14))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(218, 13, 15, 16), Color.TRANSPARENT)
            )
        }
        backBtn = makeIconButton(R.drawable.ic_vp_back, "Back", sizeDp = 44, padDp = 10) { animateExitAndFinish() }
        topBar.addView(backBtn)

        titleView = TextView(this).apply {
            setTextColor(Color.parseColor("#F4F6F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), 0, dp(8), 0)
        }
        topBar.addView(
            titleView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        counterPill = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = dotoTypeface
            fontFeatureSettings = "tnum"
            setPadding(dp(10), dp(5), dp(10), dp(5))
            minimumHeight = dp(30)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.argb(214, 22, 25, 27))
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), Color.argb(22, 255, 255, 255))
            }
            visibility = if (items.size > 1) View.VISIBLE else View.GONE
        }
        topBar.addView(counterPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })

        subtitleBtn = makeIconButton(R.drawable.ic_vp_tracks, "Subtitles", sizeDp = 44, padDp = 10) {
            setMoreMenuVisible(false)
            setSubtitleSheetVisible(!subtitleSheetVisible)
        }
        topBar.addView(subtitleBtn, LinearLayout.LayoutParams(dp(44), dp(44)).apply {
            marginEnd = dp(8)
        })

        moreBtn = makeIconButton(R.drawable.ic_vp_more, "More Options", sizeDp = 44, padDp = 10) {
            setSubtitleSheetVisible(false)
            setMoreMenuVisible(!moreMenuVisible)
        }
        topBar.addView(moreBtn)

        controlsOverlay.addView(
            topBar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )

        // Expandable Menu Pill anchored under (...) button
        moreMenuPill = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(240, 22, 25, 27))
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.argb(20, 255, 255, 255))
            }
        }

        val (loopRow, loopLbl) = makeMenuRow(R.drawable.ic_vp_loop, if (isLoopEnabled) "Loop Play: On" else "Loop Play: Off") {
            toggleLoopPlay()
        }
        loopMenuLabel = loopLbl
        moreMenuPill.addView(loopRow)

        val (subRow, subLbl) = makeMenuRow(R.drawable.ic_vp_tracks, "Subtitles: Auto") {
            setSubtitleSheetVisible(true)
        }
        subtitleMenuLabel = subLbl
        moreMenuPill.addView(subRow)

        val (audioRow, audioLbl) = makeMenuRow(R.drawable.ic_vp_tracks, "Audio Track") {
            showAudioTracksDialog()
        }
        audioMenuLabel = audioLbl
        moreMenuPill.addView(audioRow)

        val (spdRow, spdLbl) = makeMenuRow(R.drawable.ic_vp_speed, "Playback Speed (1x)") {
            showSpeedDialog()
        }
        speedMenuLabel = spdLbl
        moreMenuPill.addView(spdRow)

        val (deskRow, _) = makeMenuRow(R.drawable.ic_vp_desktop, "Open on Desktop") {
            triggerContinueOnDesktop()
        }
        desktopMenuRow = deskRow
        moreMenuPill.addView(deskRow)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val (pipRow, _) = makeMenuRow(R.drawable.ic_vp_pip, "Picture-in-Picture") {
                enterPipMode()
            }
            moreMenuPill.addView(pipRow)
        }

        val (rotRow, _) = makeMenuRow(R.drawable.ic_vp_rotate, "Rotate Screen") {
            toggleOrientation()
        }
        moreMenuPill.addView(rotRow)

        val (shareRow, _) = makeMenuRow(R.drawable.ic_vp_share, "Share") {
            player?.pause()
            updatePlayPauseButton()
            shareActiveMedia()
        }
        moreMenuPill.addView(shareRow)

        val (infoRow, _) = makeMenuRow(R.drawable.ic_vp_info, "Media Info") {
            setInfoSheetVisible(true)
        }
        moreMenuPill.addView(infoRow)

        moreMenuScroll = ScrollView(this).apply {
            visibility = View.GONE
            isVerticalScrollBarEnabled = false
            addView(
                moreMenuPill,
                ViewGroup.LayoutParams(dp(236), ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        controlsOverlay.addView(
            moreMenuScroll,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(78)
                marginEnd = dp(12)
                bottomMargin = dp(96)
            }
        )

        // Bottom bar
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = false
            setPadding(dp(16), dp(14), dp(16), dp(24))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.argb(232, 13, 15, 16), Color.TRANSPARENT)
            )
        }

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        elapsedView = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = dotoTypeface
            fontFeatureSettings = "tnum"
        }
        durationView = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.argb(200, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = dotoTypeface
            fontFeatureSettings = "tnum"
        }
        seekBar = MaterialRoundSeekBar(this).apply {
            max = 1000
            onSeekStart = {
                isScrubbing = true
                mainHandler.removeCallbacks(hideControlsRunnable)
            }
            onSeekChanged = { progressVal, fromUser ->
                if (fromUser) {
                    val dur = player?.duration ?: 0L
                    if (dur > 0L && dur != C.TIME_UNSET) {
                        elapsedView.text = formatMs(dur * progressVal / 1000L)
                    }
                }
            }
            onSeekStop = { finalProgress ->
                isScrubbing = false
                val dur = player?.duration ?: 0L
                if (dur > 0L && dur != C.TIME_UNSET) {
                    val targetMs = dur * finalProgress / 1000L
                    seekTargetMs = targetMs
                    seekGuardUntilMs = System.currentTimeMillis() + 1400L
                    elapsedView.text = formatMs(targetMs)
                    player?.seekTo(targetMs)
                }
                scheduleControlsAutoHide()
            }
        }
        timeRow.addView(elapsedView)
        timeRow.addView(seekBar, LinearLayout.LayoutParams(0, dp(36), 1f).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
        })
        timeRow.addView(durationView)
        bottomBar.addView(timeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val transportRow = FrameLayout(this).apply {
            setPadding(0, dp(10), 0, 0)
        }
        val centerGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        prevBtn = makeIconButton(R.drawable.ic_vp_prev, "Previous", sizeDp = 46, padDp = 11) {
            if (currentIndex > 0) {
                if (items.getOrNull(currentIndex)?.isVideo == true) saveResumePosition()
                viewPager.setCurrentItem(currentIndex - 1, true)
            } else {
                Toast.makeText(applicationContext, "First item", Toast.LENGTH_SHORT).show()
            }
        }
        playPauseBtn = makeIconButton(
            R.drawable.ic_vp_pause,
            "Play or Pause",
            sizeDp = 58,
            padDp = 15,
            bgColor = Color.parseColor("#A6D957"),
            strokeColor = 0,
            iconTint = Color.parseColor("#111D04")
        ) {
            val p = player ?: return@makeIconButton
            if (p.playbackState == Player.STATE_ENDED) {
                p.seekTo(0L)
                p.play()
            } else if (p.isPlaying) {
                p.pause()
            } else {
                p.play()
            }
            updatePlayPauseButton()
        }
        nextBtn = makeIconButton(R.drawable.ic_vp_next, "Next", sizeDp = 46, padDp = 11) {
            if (currentIndex < items.size - 1) {
                if (items.getOrNull(currentIndex)?.isVideo == true) saveResumePosition()
                viewPager.setCurrentItem(currentIndex + 1, true)
            } else {
                Toast.makeText(applicationContext, "Last item", Toast.LENGTH_SHORT).show()
            }
        }
        rotateBtn = makeIconButton(R.drawable.ic_vp_rotate, "Rotate Screen", sizeDp = 42, padDp = 9) {
            toggleOrientation()
        }

        val sideParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
        }
        val playParams = LinearLayout.LayoutParams(dp(58), dp(58)).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
        }
        centerGroup.addView(prevBtn, sideParams)
        centerGroup.addView(playPauseBtn, playParams)
        centerGroup.addView(nextBtn, sideParams)

        transportRow.addView(
            centerGroup,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
        transportRow.addView(
            rotateBtn,
            FrameLayout.LayoutParams(dp(42), dp(42), Gravity.END or Gravity.CENTER_VERTICAL)
        )
        bottomBar.addView(transportRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        controlsOverlay.addView(
            bottomBar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )

        buildPhotoBottomBar()

        rootFrame.addView(
            controlsOverlay,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        buildSubtitleSheetUi()
        buildInfoSheetUi()
        setContentView(rootFrame)
        ViewCompat.setOnApplyWindowInsetsListener(controlsOverlay) { _, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
            insetStartPx = safe.left
            insetEndPx = safe.right
            insetTopPx = safe.top
            insetBottomPx = safe.bottom
            applyControlBarInsets()
            insets
        }
        ViewCompat.requestApplyInsets(controlsOverlay)
    }

    private fun applyControlBarInsets() {
        val safeLeft = maxOf(dp(16), insetStartPx + dp(12))
        val safeRight = maxOf(dp(16), insetEndPx + dp(12))
        val safeTop = maxOf(dp(20), insetTopPx + dp(10))
        val safeBottom = maxOf(dp(20), insetBottomPx + dp(12))
        if (::topBar.isInitialized) {
            topBar.setPadding(safeLeft, safeTop, safeRight, dp(14))
        }
        if (::bottomBar.isInitialized) {
            bottomBar.setPadding(safeLeft, dp(14), safeRight, safeBottom)
        }
        if (::photoBottomBar.isInitialized) {
            photoBottomBar.setPadding(safeLeft, dp(12), safeRight, safeBottom)
        }
        if (::moreMenuScroll.isInitialized) {
            val lp = (moreMenuScroll.layoutParams as? FrameLayout.LayoutParams)
            if (lp != null) {
                lp.topMargin = safeTop + dp(52)
                lp.marginEnd = safeRight
                moreMenuScroll.layoutParams = lp
            }
        }
    }

    private fun toggleLoopPlay() {
        isLoopEnabled = !isLoopEnabled
        saveSubtitlePrefs()
        player?.repeatMode = if (isLoopEnabled) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        updateTrackStatusLabels()
        showHud(if (isLoopEnabled) "Loop Play: On" else "Loop Play: Off")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enterImmersiveMode()
        if (::controlsOverlay.isInitialized) {
            ViewCompat.requestApplyInsets(controlsOverlay)
            controlsOverlay.post { applyControlBarInsets() }
        }
    }

    private fun makeSheetChip(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.argb(65, 255, 255, 255))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.argb(55, 255, 255, 255))
            }
            setOnClickListener { onClick() }
        }
    }

    private fun buildSubtitleSheetUi() {
        subtitleSheetBackdrop = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(145, 0, 0, 0))
            visibility = View.GONE
            setOnClickListener { setSubtitleSheetVisible(false) }
        }

        subtitleSheetCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.argb(246, 22, 25, 27))
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.argb(22, 255, 255, 255))
            }
            isClickable = true
            isFocusable = true
        }

        // Sheet Header: Title + ON/OFF Toggle Pill + Close button
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val sheetTitle = TextView(this).apply {
            text = "Subtitles"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        }
        header.addView(sheetTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        subtitleMasterToggleBtn = TextView(this).apply {
            text = "ON"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { toggleMasterSubtitles() }
        }
        header.addView(subtitleMasterToggleBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(10)
        })

        val closeBtn = TextView(this).apply {
            text = "Close"
            setTextColor(Color.argb(210, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(40, 255, 255, 255))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener { setSubtitleSheetVisible(false) }
        }
        header.addView(closeBtn)
        subtitleSheetCard.addView(header)

        // Scrollable Tracks + Folder Sidecars List
        subtitleTrackListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val listScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            addView(subtitleTrackListContainer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        subtitleSheetCard.addView(
            listScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                bottomMargin = dp(10)
            }
        )

        // Divider
        subtitleSheetCard.addView(View(this).apply {
            setBackgroundColor(Color.argb(45, 255, 255, 255))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            bottomMargin = dp(10)
        })

        // Appearance Row 1: Size
        val sizeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        sizeRow.addView(TextView(this).apply {
            text = "Size"
            setTextColor(Color.argb(190, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT))
        subSizeButtons.clear()
        listOf("S", "M", "L", "XL").forEachIndexed { idx, lbl ->
            val chip = makeSheetChip(lbl) {
                subSizeIdx = idx
                saveSubtitlePrefs()
                applySubtitleCaptionStyle()
                syncSubtitleSheetAppearanceChips()
            }
            subSizeButtons.add(chip)
            sizeRow.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx > 0) marginStart = dp(6)
            })
        }
        subtitleSheetCard.addView(sizeRow)

        // Appearance Row 2: Style
        val styleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        styleRow.addView(TextView(this).apply {
            text = "Style"
            setTextColor(Color.argb(190, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT))
        subStyleButtons.clear()
        listOf("Outline", "Box", "Shadow").forEachIndexed { idx, lbl ->
            val chip = makeSheetChip(lbl) {
                subStyleIdx = idx
                saveSubtitlePrefs()
                applySubtitleCaptionStyle()
                syncSubtitleSheetAppearanceChips()
            }
            subStyleButtons.add(chip)
            styleRow.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx > 0) marginStart = dp(6)
            })
        }
        subtitleSheetCard.addView(styleRow)

        // Action Row: Pick from Device + Rescan Folder
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val deviceBtn = makeSheetChip("+ Pick from Device") {
            setSubtitleSheetVisible(false)
            subtitlePickerLauncher.launch(arrayOf("*/*"))
        }
        val rescanBtn = makeSheetChip("Refresh Folder") {
            discoverFolderSubtitlesForCurrentVideo(forceRefresh = true)
        }
        actionRow.addView(deviceBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply {
            marginEnd = dp(8)
        })
        actionRow.addView(rescanBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        subtitleSheetCard.addView(actionRow)

        subtitleSheetBackdrop.addView(
            subtitleSheetCard,
            FrameLayout.LayoutParams(
                dp(430),
                dp(430),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                marginStart = dp(12)
                marginEnd = dp(12)
                bottomMargin = dp(14)
            }
        )
        rootFrame.addView(
            subtitleSheetBackdrop,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    private fun syncSubtitleSheetAppearanceChips() {
        subSizeButtons.forEachIndexed { idx, btn ->
            val active = idx == subSizeIdx
            btn.setTextColor(if (active) Color.parseColor("#111D04") else Color.parseColor("#F4F6F8"))
            btn.background = GradientDrawable().apply {
                setColor(if (active) Color.parseColor("#A6D957") else Color.argb(38, 255, 255, 255))
                cornerRadius = dp(10).toFloat()
            }
        }
        subStyleButtons.forEachIndexed { idx, btn ->
            val active = idx == subStyleIdx
            btn.setTextColor(if (active) Color.parseColor("#111D04") else Color.parseColor("#F4F6F8"))
            btn.background = GradientDrawable().apply {
                setColor(if (active) Color.parseColor("#A6D957") else Color.argb(38, 255, 255, 255))
                cornerRadius = dp(10).toFloat()
            }
        }
    }

    private fun syncPagerInputEnabled() {
        if (!::viewPager.isInitialized) return
        viewPager.isUserInputEnabled = !moreMenuVisible && !subtitleSheetVisible && !infoSheetVisible && !isSpeedBoostActive
    }

    private fun setInfoSheetVisible(visible: Boolean) {
        infoSheetVisible = visible
        if (::infoSheetBackdrop.isInitialized) {
            infoSheetBackdrop.visibility = if (visible) View.VISIBLE else View.GONE
            if (visible) {
                infoSheetBackdrop.bringToFront()
                infoSheetCard.setPadding(dp(18), dp(12), dp(18), maxOf(dp(24), insetBottomPx + dp(18)))
            }
        }
        syncPagerInputEnabled()
        if (visible) {
            moreMenuVisible = false
            moreMenuScroll.visibility = View.GONE
            subtitleSheetVisible = false
            subtitleSheetBackdrop.visibility = View.GONE
            mainHandler.removeCallbacks(hideControlsRunnable)
            val item = items.getOrNull(currentIndex)
            if (item != null) populateInfoSheet(item)
        } else {
            scheduleControlsAutoHide()
        }
    }

    private fun setSubtitleSheetVisible(visible: Boolean) {
        subtitleSheetVisible = visible
        subtitleSheetBackdrop.visibility = if (visible) View.VISIBLE else View.GONE
        syncPagerInputEnabled()
        if (visible) {
            moreMenuVisible = false
            moreMenuScroll.visibility = View.GONE
            mainHandler.removeCallbacks(hideControlsRunnable)
            val maxW = (rootFrame.width - dp(24)).coerceIn(dp(280), dp(460))
            val maxH = (rootFrame.height - dp(36)).coerceIn(dp(260), dp(440))
            subtitleSheetCard.layoutParams = (subtitleSheetCard.layoutParams as FrameLayout.LayoutParams).apply {
                width = maxW
                height = maxH
            }
            populateSubtitleSheet()
            syncSubtitleSheetAppearanceChips()
        } else {
            scheduleControlsAutoHide()
        }
    }

    private fun setMoreMenuVisible(visible: Boolean) {
        moreMenuVisible = visible
        moreMenuScroll.visibility = if (visible) View.VISIBLE else View.GONE
        syncPagerInputEnabled()
        if (visible) {
            mainHandler.removeCallbacks(hideControlsRunnable)
            updateTrackStatusLabels()
        } else {
            scheduleControlsAutoHide()
        }
    }

    private fun applyModeChrome(isVideo: Boolean) {
        if (::bottomBar.isInitialized) bottomBar.visibility = if (isVideo) View.VISIBLE else View.GONE
        if (::photoBottomBar.isInitialized) photoBottomBar.visibility = if (isVideo) View.GONE else View.VISIBLE
        if (::subtitleBtn.isInitialized) subtitleBtn.visibility = if (isVideo) View.VISIBLE else View.GONE
        if (::moreBtn.isInitialized) moreBtn.visibility = if (isVideo) View.VISIBLE else View.GONE
        if (!isVideo) {
            moreMenuVisible = false
            if (::moreMenuScroll.isInitialized) moreMenuScroll.visibility = View.GONE
            subtitleSheetVisible = false
            if (::subtitleSheetBackdrop.isInitialized) subtitleSheetBackdrop.visibility = View.GONE
            loadingSpinner.visibility = View.GONE
            seekHudLayout.visibility = View.GONE
            speedBoostPill.visibility = View.GONE
            hudPill.visibility = View.GONE
            val curItem = items.getOrNull(currentIndex)
            val isLocalPhoto = curItem != null && (curItem.isLocal || isLocalMediaPath(curItem.relativePath))
            if (::photoDownloadBtn.isInitialized) photoDownloadBtn.visibility = if (isLocalPhoto) View.GONE else View.VISIBLE
            if (::photoDesktopBtn.isInitialized) photoDesktopBtn.visibility = if (isLocalPhoto) View.GONE else View.VISIBLE
            if (::filmstripRecycler.isInitialized) {
                filmstripRecycler.visibility = if (items.size > 1) View.VISIBLE else View.GONE
            }
            syncPagerInputEnabled()
        } else {
            infoSheetVisible = false
            if (::infoSheetBackdrop.isInitialized) infoSheetBackdrop.visibility = View.GONE
        }
    }

    private fun resetPlayerViewTransform() {
        playerView.animate().cancel()
        playerView.translationX = 0f
        playerView.translationY = 0f
        playerView.scaleX = 1f
        playerView.scaleY = 1f
        playerView.alpha = 1f
        if (::viewPager.isInitialized) {
            viewPager.animate().cancel()
            viewPager.translationX = 0f
            viewPager.translationY = 0f
            viewPager.scaleX = 1f
            viewPager.scaleY = 1f
            viewPager.alpha = 1f
        }
    }

    private fun detachPlayerFromHost() {
        resetPlayerViewTransform()
        (playerView.parent as? ViewGroup)?.removeView(playerView)
        (videoGestureOverlay.parent as? ViewGroup)?.removeView(videoGestureOverlay)
    }

    private fun attachPlayerToPosition(position: Int) {
        val holder = pagerAdapter.videoHolders[position] ?: return
        detachPlayerFromHost()
        val matchLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        holder.container.addView(playerView, matchLp)
        holder.container.addView(videoGestureOverlay, matchLp)
    }

    private fun handlePageSelected(position: Int, isInitial: Boolean) {
        if (position < 0 || position >= items.size) return
        pendingVideoBindRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingVideoBindRunnable = null

        val prevItem = items.getOrNull(currentIndex)
        if (!isInitial && prevItem != null && prevItem.isVideo) {
            saveResumePosition()
            player?.pause()
        }

        currentIndex = position
        deleteArmedPath = ""
        deleteArmedUntilMs = 0L
        val item = items[position]
        titleView.text = item.name
        if (::counterPill.isInitialized) {
            if (items.size > 1) {
                counterPill.text = "${position + 1} / ${items.size}"
                counterPill.visibility = View.VISIBLE
            } else {
                counterPill.visibility = View.GONE
            }
        }
        if (::filmstripAdapter.isInitialized) {
            filmstripAdapter.notifyDataSetChanged()
            filmstripRecycler.post {
                try { filmstripRecycler.smoothScrollToPosition(position) } catch (_: Exception) {}
            }
        }
        prevBtn.alpha = if (position > 0) 1f else 0.38f
        nextBtn.alpha = if (position < items.size - 1) 1f else 0.38f
        rootFrame.setBackgroundColor(Color.parseColor("#0D0F10"))
        controlsOverlay.alpha = 1f
        applyModeChrome(item.isVideo)
        setControlsVisible(true)

        if (item.isVideo) {
            val delayMs = if (isInitial) 0L else 150L
            val runnable = Runnable {
                pendingVideoBindRunnable = null
                if (currentIndex != position) return@Runnable
                attachPlayerToPosition(position)
                loadVideoAt(position)
            }
            pendingVideoBindRunnable = runnable
            if (delayMs == 0L) {
                viewPager.post(runnable)
            } else {
                mainHandler.postDelayed(runnable, delayMs)
            }
        } else {
            detachPlayerFromHost()
            player?.stop()
        }

        // Preload adjacent thumbnails (±1)
        items.getOrNull(position - 1)?.let { MediaPhotoLoader.preloadThumb(this, it, backendOrigin, authToken) }
        items.getOrNull(position + 1)?.let { MediaPhotoLoader.preloadThumb(this, it, backendOrigin, authToken) }
    }

    private inner class PhotoViewHolder(
        val container: FrameLayout,
        val photoView: ZoomablePhotoView,
        val spinner: ProgressBar
    ) : RecyclerView.ViewHolder(container)

    private inner class VideoViewHolder(
        val container: FrameLayout,
        val posterView: ImageView
    ) : RecyclerView.ViewHolder(container)

    private inner class UnifiedMediaPagerAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        val videoHolders = mutableMapOf<Int, VideoViewHolder>()

        override fun getItemCount(): Int = items.size

        override fun getItemViewType(position: Int): Int =
            if (items[position].isVideo) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val frame = FrameLayout(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(Color.TRANSPARENT)
            }
            return if (viewType == 1) {
                val poster = ImageView(parent.context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(Color.BLACK)
                }
                frame.addView(
                    poster,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                VideoViewHolder(frame, poster)
            } else {
                val zoomView = ZoomablePhotoView(parent.context).apply {
                    setBackgroundColor(Color.TRANSPARENT)
                }
                val spinner = ProgressBar(parent.context).apply {
                    isIndeterminate = true
                    visibility = View.VISIBLE
                }
                frame.addView(
                    zoomView,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                frame.addView(spinner, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
                PhotoViewHolder(frame, zoomView, spinner)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = items[position]
            if (holder is VideoViewHolder) {
                videoHolders[position] = holder
                holder.posterView.visibility = View.VISIBLE
                MediaPhotoLoader.loadVideoPoster(holder.container.context, holder.posterView, item, backendOrigin, authToken)
                if (position == currentIndex && pendingVideoBindRunnable == null && playerView.parent == null) {
                    attachPlayerToPosition(position)
                }
            } else if (holder is PhotoViewHolder) {
                holder.photoView.resetZoom()
                holder.spinner.visibility = View.VISIBLE
                holder.photoView.onSingleTap = {
                    setControlsVisible(!controlsVisible)
                }
                holder.photoView.onVerticalDismissDrag = { _, progress ->
                    val bgAlpha = ((1f - progress * 0.85f) * 255f).toInt().coerceIn(24, 255)
                    rootFrame.setBackgroundColor(Color.argb(bgAlpha, 13, 15, 16))
                    controlsOverlay.alpha = (1f - progress * 1.4f).coerceIn(0f, 1f)
                }
                holder.photoView.onVerticalDismissCancel = {
                    rootFrame.setBackgroundColor(Color.parseColor("#0D0F10"))
                    controlsOverlay.animate().alpha(1f).setDuration(180L).start()
                }
                holder.photoView.onVerticalDismissCommit = { dy ->
                    val dir = if (dy < 0f) -1f else 1f
                    val flyY = dir * maxOf(rootFrame.height * 0.6f, 360f)
                    controlsOverlay.animate().alpha(0f).setDuration(160L).start()
                    holder.photoView.animate()
                        .translationY(flyY)
                        .scaleX(0.72f)
                        .scaleY(0.72f)
                        .alpha(0f)
                        .setDuration(200L)
                        .withEndAction {
                            finish()
                            overridePendingTransition(0, android.R.anim.fade_out)
                        }
                        .start()
                }
                MediaPhotoLoader.loadInto(
                    context = holder.container.context,
                    imageView = holder.photoView,
                    item = item,
                    backendOrigin = backendOrigin,
                    authToken = authToken,
                    sizeHint = 1920,
                    onFinished = {
                        holder.spinner.visibility = View.GONE
                    }
                )
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is VideoViewHolder) {
                val pos = videoHolders.entries.firstOrNull { it.value === holder }?.key
                if (pos != null) videoHolders.remove(pos)
                if (playerView.parent === holder.container) {
                    detachPlayerFromHost()
                }
            } else if (holder is PhotoViewHolder) {
                holder.photoView.resetZoom()
                holder.photoView.tag = null
                holder.photoView.setImageDrawable(null)
            }
            super.onViewRecycled(holder)
        }
    }

    private fun createVideoGestureOverlay(): View {
        val gestureView = View(this)
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        var downRawX = 0f
        var downRawY = 0f
        var draggingVertical = false
        var draggingVertDismiss = false
        var vertDismissTracker: VelocityTracker? = null
        var startBrightness = 0.5f
        var startVolume = 0
        var maxVolume = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (moreMenuVisible) {
                    setMoreMenuVisible(false)
                    return true
                }
                setControlsVisible(!controlsVisible)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (moreMenuVisible) {
                    setMoreMenuVisible(false)
                    return true
                }
                val half = rootFrame.width / 2f
                if (e.x < half) {
                    seekByDelta(-10_000L)
                } else {
                    seekByDelta(10_000L)
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                val p = player ?: return
                if (!draggingVertical && p.isPlaying) {
                    isSpeedBoostActive = true
                    speedBeforeBoost = currentSpeed
                    p.setPlaybackSpeed(2.0f)
                    speedBoostPill.visibility = View.VISIBLE
                    syncPagerInputEnabled()
                    gestureView.parent?.requestDisallowInterceptTouchEvent(true)
                    try {
                        rootFrame.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    } catch (_: Exception) {
                    }
                }
            }
        })

        gestureView.setOnTouchListener { v, ev ->
            detector.onTouchEvent(ev)
            val screenEv = MotionEvent.obtain(ev)
            screenEv.offsetLocation(ev.rawX - ev.x, ev.rawY - ev.y)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    draggingVertical = false
                    draggingVertDismiss = false
                    vertDismissTracker?.recycle()
                    vertDismissTracker = VelocityTracker.obtain()
                    vertDismissTracker?.addMovement(screenEv)
                    val lp = window.attributes
                    startBrightness = if (lp.screenBrightness in 0f..1f) lp.screenBrightness else 0.5f
                    startVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                    maxVolume = (audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
                }
                MotionEvent.ACTION_MOVE -> {
                    vertDismissTracker?.addMovement(screenEv)
                    if (isSpeedBoostActive) {
                        screenEv.recycle()
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        return@setOnTouchListener true
                    }
                    val rawDy = ev.rawY - downRawY
                    val dy = downRawY - ev.rawY
                    val dx = ev.rawX - downRawX
                    if (!draggingVertical && !draggingVertDismiss) {
                        if (abs(dx) > abs(rawDy) * 1.35f && abs(dx) > dp(14)) {
                            screenEv.recycle()
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                            return@setOnTouchListener false
                        } else if (abs(rawDy) > dp(24) && abs(rawDy) > abs(dx) * 1.3f) {
                            if (controlsVisible && !moreMenuVisible && !subtitleSheetVisible && !infoSheetVisible) {
                                draggingVertDismiss = true
                            } else {
                                draggingVertical = true
                            }
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                    }
                    if (draggingVertDismiss) {
                        // Translate viewPager atomically so posterView & TextureView never separate into 2 layers
                        viewPager.translationX = dx * 0.2f
                        viewPager.translationY = rawDy * 0.9f
                        val absDy = abs(rawDy)
                        val s = (1f - absDy / 1100f).coerceAtLeast(0.78f)
                        viewPager.scaleX = s
                        viewPager.scaleY = s
                        val progress = (absDy / 340f).coerceIn(0f, 1f)
                        val bgAlpha = ((1f - progress * 0.85f) * 255f).toInt().coerceIn(24, 255)
                        rootFrame.setBackgroundColor(Color.argb(bgAlpha, 13, 15, 16))
                        controlsOverlay.alpha = (1f - progress * 1.4f).coerceIn(0f, 1f)
                    } else if (draggingVertical && rootFrame.height > 0) {
                        val deltaRatio = dy / (rootFrame.height * 0.65f)
                        if (downRawX < rootFrame.width / 2f) {
                            val nextB = (startBrightness + deltaRatio).coerceIn(0.05f, 1.0f)
                            window.attributes = window.attributes.apply { screenBrightness = nextB }
                            showHud("Brightness ${(nextB * 100).toInt()}%")
                        } else if (audioManager != null) {
                            val nextVol = (startVolume + (deltaRatio * maxVolume).toInt()).coerceIn(0, maxVolume)
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                            showHud("Volume ${(nextVol * 100 / maxVolume)}%")
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    vertDismissTracker?.addMovement(screenEv)
                    val vy = vertDismissTracker?.let {
                        it.computeCurrentVelocity(1000)
                        it.yVelocity
                    } ?: 0f
                    vertDismissTracker?.recycle()
                    vertDismissTracker = null

                    if (draggingVertDismiss) {
                        val finalDy = viewPager.translationY
                        draggingVertDismiss = false
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        if (ev.actionMasked == MotionEvent.ACTION_UP &&
                            (abs(finalDy) >= dp(96) || abs(vy) >= 900f)
                        ) {
                            val dir = if (finalDy < 0f) -1f else 1f
                            val flyY = dir * maxOf(rootFrame.height * 0.6f, 360f)
                            controlsOverlay.animate().alpha(0f).setDuration(160L).start()
                            viewPager.animate()
                                .translationY(flyY)
                                .scaleX(0.76f)
                                .scaleY(0.76f)
                                .alpha(0f)
                                .setDuration(200L)
                                .withEndAction {
                                    finish()
                                    overridePendingTransition(0, android.R.anim.fade_out)
                                }
                                .start()
                        } else {
                            viewPager.animate()
                                .translationX(0f)
                                .translationY(0f)
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(220L)
                                .start()
                            rootFrame.setBackgroundColor(Color.parseColor("#0D0F10"))
                            controlsOverlay.animate().alpha(1f).setDuration(180L).start()
                        }
                        screenEv.recycle()
                        return@setOnTouchListener true
                    }
                    draggingVertical = false
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    if (isSpeedBoostActive) {
                        isSpeedBoostActive = false
                        player?.setPlaybackSpeed(speedBeforeBoost)
                        speedBoostPill.visibility = View.GONE
                        syncPagerInputEnabled()
                    }
                }
            }
            screenEv.recycle()
            true
        }
        return gestureView
    }

    private fun showHud(msg: String) {
        hudPill.text = msg
        hudPill.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideHudRunnable)
        mainHandler.postDelayed(hideHudRunnable, 900L)
    }

    private fun seekByDelta(deltaMs: Long) {
        val p = player ?: return
        val dur = p.duration
        val next = (p.currentPosition + deltaMs).coerceAtLeast(0L).let {
            if (dur > 0L && dur != C.TIME_UNSET) it.coerceAtMost(dur) else it
        }
        seekTargetMs = next
        seekGuardUntilMs = System.currentTimeMillis() + 1400L
        p.seekTo(next)
        val dir = if (deltaMs < 0) -1 else 1
        cumulativeSeekDeltaMs = if (lastSeekDir == dir) cumulativeSeekDeltaMs + deltaMs else deltaMs
        lastSeekDir = dir
        val secAbs = (abs(cumulativeSeekDeltaMs) / 1000L).coerceAtLeast(1L)
        seekHudIcon.setImageResource(if (dir < 0) R.drawable.ic_vp_rewind else R.drawable.ic_vp_forward)
        seekHudText.text = if (dir < 0) "-${secAbs}s" else "+${secAbs}s"
        val lp = (seekHudLayout.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = if (dir < 0) (Gravity.START or Gravity.CENTER_VERTICAL) else (Gravity.END or Gravity.CENTER_VERTICAL)
            marginStart = if (dir < 0) dp(36) else 0
            marginEnd = if (dir > 0) dp(36) else 0
        }
        seekHudLayout.layoutParams = lp
        seekHudLayout.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideSeekHudRunnable)
        mainHandler.postDelayed(hideSeekHudRunnable, 850L)
        updateProgressUi()
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        controlsOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            moreMenuVisible = false
            moreMenuScroll.visibility = View.GONE
            if (::subtitleSheetBackdrop.isInitialized) {
                subtitleSheetVisible = false
                subtitleSheetBackdrop.visibility = View.GONE
            }
            mainHandler.removeCallbacks(hideControlsRunnable)
            enterImmersiveMode()
        } else {
            updateTrackStatusLabels()
            scheduleControlsAutoHide()
        }
    }

    private fun scheduleControlsAutoHide() {
        mainHandler.removeCallbacks(hideControlsRunnable)
        if (!moreMenuVisible && !subtitleSheetVisible) {
            mainHandler.postDelayed(hideControlsRunnable, 3500L)
        }
    }

    private fun initPlayer() {
        val headers = mutableMapOf<String, String>()
        if (authToken.isNotEmpty()) {
            headers["Authorization"] = "Bearer $authToken"
        }
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("MyServerAndroid-Media3")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(30000)
            .setDefaultRequestProperties(headers)

        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        val exo = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttrs, true)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory))
            .build()
        exo.repeatMode = if (isLoopEnabled) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF

        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .setSelectUndeterminedTextLanguage(true)
            .setIgnoredTextSelectionFlags(0)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitlePrefEnabled)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (items.getOrNull(currentIndex)?.isVideo != true) return
                loadingSpinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                if (state == Player.STATE_READY) {
                    if (seekTargetMs >= 0L && abs(exo.currentPosition - seekTargetMs) < 3000L) {
                        seekGuardUntilMs = 0L
                        seekTargetMs = -1L
                    }
                    maybeRestoreResumePosition()
                    ensureBestSubtitleSelected(exo.currentTracks)
                    updateProgressUi()
                    updateTrackStatusLabels()
                    if (subtitleSheetVisible) populateSubtitleSheet()
                    scheduleControlsAutoHide()
                } else if (state == Player.STATE_ENDED) {
                    items.getOrNull(currentIndex)?.let { clearResumePosition(it.relativePath) }
                    updatePlayPauseButton()
                    setControlsVisible(true)
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (pendingSelectExternalSubtitle) {
                    val lastTextGroup = tracks.groups.lastOrNull { it.type == C.TRACK_TYPE_TEXT && it.length > 0 }
                    if (lastTextGroup != null) {
                        pendingSelectExternalSubtitle = false
                        subtitlePrefEnabled = true
                        saveSubtitlePrefs()
                        exo.trackSelectionParameters = exo.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setSelectUndeterminedTextLanguage(true)
                            .setIgnoredTextSelectionFlags(0)
                            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                            .addOverride(TrackSelectionOverride(lastTextGroup.mediaTrackGroup, 0))
                            .build()
                    }
                } else {
                    ensureBestSubtitleSelected(tracks)
                }
                updateTrackStatusLabels()
                if (subtitleSheetVisible) populateSubtitleSheet()
            }

            override fun onRenderedFirstFrame() {
                pagerAdapter.videoHolders[currentIndex]?.posterView?.visibility = View.INVISIBLE
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePlayPauseButton()
                if (isPlaying) scheduleControlsAutoHide()
            }

            override fun onPlayerError(error: PlaybackException) {
                loadingSpinner.visibility = View.GONE
                Toast.makeText(
                    applicationContext,
                    "Playback error: ${error.localizedMessage ?: "Unsupported format"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        })

        player = exo
        playerView.player = exo
        mainHandler.post(progressTicker)
    }

    private fun loadVideoAt(index: Int) {
        currentIndex = index.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        resumedOnceForTrack = false
        autoSelectedTrackOnceForVideo = false
        autoAttachedSidecarOnceForVideo = false
        attachedSidecarRelPath = ""
        seekGuardUntilMs = 0L
        seekTargetMs = -1L
        externalSubtitles.clear()
        pendingSelectExternalSubtitle = false
        folderSubtitleEntries.clear()

        val item = items.getOrNull(currentIndex) ?: return
        if (!item.isVideo) return
        titleView.text = item.name
        prevBtn.alpha = if (currentIndex > 0) 1f else 0.38f
        nextBtn.alpha = if (currentIndex < items.size - 1) 1f else 0.38f

        val isLocalFile = isLocalMediaPath(item.relativePath)
        desktopMenuRow.visibility = if (isLocalFile) View.GONE else View.VISIBLE
        currentStreamUrl = if (isLocalFile) {
            if (item.relativePath.startsWith("file://")) item.relativePath
            else Uri.fromFile(java.io.File(item.relativePath)).toString()
        } else {
            val encodedPath = URLEncoder.encode(item.relativePath, "UTF-8")
            "$backendOrigin/api/v1/storage/stream?path=$encodedPath&full_range=1"
        }
        val p = player ?: return
        p.trackSelectionParameters = p.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setSelectUndeterminedTextLanguage(true)
            .setIgnoredTextSelectionFlags(0)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subtitlePrefEnabled)
            .build()
        p.setMediaItem(MediaItem.fromUri(Uri.parse(currentStreamUrl)))
        p.prepare()
        p.setPlaybackSpeed(currentSpeed)
        p.playWhenReady = true
        updateTrackStatusLabels()
        setControlsVisible(true)
        if (!isLocalFile) {
            discoverFolderSubtitlesForCurrentVideo(forceRefresh = false)
        }
    }

    private fun formatLanguageName(rawLang: String?): String {
        val code = (rawLang ?: "").trim()
        if (code.isEmpty() || code.equals("und", ignoreCase = true)) return "Track"
        return try {
            val disp = Locale.forLanguageTag(code.replace('_', '-')).getDisplayLanguage(Locale.ENGLISH)
            if (!disp.isNullOrBlank() && !disp.equals(code, ignoreCase = true)) disp else code.uppercase(Locale.ENGLISH)
        } catch (_: Exception) {
            code.uppercase(Locale.ENGLISH)
        }
    }

    private fun formatSubtitleCodecBadge(mime: String?): String {
        val m = (mime ?: "").lowercase(Locale.ENGLISH)
        return when {
            m.contains("subrip") -> "SRT"
            m.contains("vtt") -> "VTT"
            m.contains("ssa") || m.contains("ass") -> "ASS"
            m.contains("ttml") -> "TTML"
            m.contains("pgs") -> "PGS"
            m.contains("vobsub") -> "VobSub"
            m.contains("cea") -> "CC"
            else -> ""
        }
    }

    private fun formatSubtitleTrackLabel(fmt: androidx.media3.common.Format, idx: Int): String {
        val langName = formatLanguageName(fmt.language)
        val lbl = (fmt.label ?: "").trim()
        val codec = formatSubtitleCodecBadge(fmt.sampleMimeType)
        val base = when {
            lbl.isNotEmpty() && langName != "Track" && !lbl.contains(langName, ignoreCase = true) -> "$langName ($lbl)"
            lbl.isNotEmpty() -> lbl
            langName != "Track" -> langName
            else -> "Subtitle $idx"
        }
        return if (codec.isNotEmpty()) "$base · $codec" else base
    }

    private fun ensureBestSubtitleSelected(tracks: Tracks) {
        val p = player ?: return
        if (!subtitlePrefEnabled || autoSelectedTrackOnceForVideo) return
        val anyTextGroup = tracks.groups.any { it.type == C.TRACK_TYPE_TEXT && it.length > 0 }
        if (!anyTextGroup) {
            maybeAutoAttachMatchingSidecar(tracks)
            return
        }
        val alreadySelected = tracks.groups.any { it.type == C.TRACK_TYPE_TEXT && it.isSelected }
        if (alreadySelected) {
            autoSelectedTrackOnceForVideo = true
            return
        }
        var bestGroup: Tracks.Group? = null
        var bestIdx = -1
        var bestScore = -1
        val pref = preferredSubLang.lowercase(Locale.ENGLISH)
        for (g in tracks.groups) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val lang = (g.getTrackFormat(i).language ?: "").lowercase(Locale.ENGLISH)
                val score = when {
                    pref.isNotEmpty() && lang.startsWith(pref) -> 100
                    lang.startsWith("ind") || lang == "id" -> 80
                    lang.startsWith("eng") || lang == "en" -> 60
                    else -> 20
                }
                if (score > bestScore) {
                    bestScore = score
                    bestGroup = g
                    bestIdx = i
                }
            }
        }
        if (bestGroup != null && bestIdx >= 0) {
            autoSelectedTrackOnceForVideo = true
            p.trackSelectionParameters = p.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setSelectUndeterminedTextLanguage(true)
                .setIgnoredTextSelectionFlags(0)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .addOverride(TrackSelectionOverride(bestGroup.mediaTrackGroup, bestIdx))
                .build()
        }
    }

    private fun maybeAutoAttachMatchingSidecar(tracks: Tracks) {
        if (!subtitlePrefEnabled || autoAttachedSidecarOnceForVideo) return
        val hasSupportedEmbedded = tracks.groups.any { g ->
            g.type == C.TRACK_TYPE_TEXT && (0 until g.length).any { g.isTrackSupported(it) }
        }
        if (hasSupportedEmbedded) return
        val item = items.getOrNull(currentIndex) ?: return
        if (!item.isVideo) return
        val videoBase = item.name.substringBeforeLast('.').lowercase(Locale.ENGLISH)
        val match = folderSubtitleEntries.firstOrNull { entry ->
            val subBase = entry.name.substringBeforeLast('.').lowercase(Locale.ENGLISH)
            subBase == videoBase || subBase.startsWith("$videoBase.")
        } ?: return
        autoAttachedSidecarOnceForVideo = true
        attachedSidecarRelPath = match.relativePath
        val mime = guessSubtitleMimeType(match.name) ?: MimeTypes.APPLICATION_SUBRIP
        val encSub = URLEncoder.encode(match.relativePath, "UTF-8")
        val subUrl = "$backendOrigin/api/v1/storage/stream?path=$encSub&full_range=1"
        attachExternalSubtitle(Uri.parse(subUrl), match.name, mime, silent = true)
    }

    private fun attachExternalSubtitle(uri: Uri, label: String, mimeType: String, silent: Boolean = false) {
        val p = player ?: return
        val resumePos = p.currentPosition.coerceAtLeast(0L)
        val wasPlaying = p.playWhenReady
        resumedOnceForTrack = true
        subtitlePrefEnabled = true
        saveSubtitlePrefs()

        val subCfg = MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mimeType)
            .setLabel(label)
            .setLanguage("und")
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        externalSubtitles.add(subCfg)
        pendingSelectExternalSubtitle = true

        val mediaItem = MediaItem.Builder()
            .setUri(Uri.parse(currentStreamUrl))
            .setSubtitleConfigurations(externalSubtitles.toList())
            .build()

        p.trackSelectionParameters = p.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setSelectUndeterminedTextLanguage(true)
            .setIgnoredTextSelectionFlags(0)
            .build()
        p.setMediaItem(mediaItem, resumePos)
        p.prepare()
        p.setPlaybackSpeed(currentSpeed)
        p.playWhenReady = wasPlaying
        if (!silent) {
            Toast.makeText(applicationContext, "Loaded subtitle: $label", Toast.LENGTH_SHORT).show()
        }
        updateTrackStatusLabels()
    }

    private fun updatePlayPauseButton() {
        val playing = player?.isPlaying == true
        playPauseBtn.setImageResource(if (playing) R.drawable.ic_vp_pause else R.drawable.ic_vp_play)
        playPauseBtn.contentDescription = if (playing) "Pause" else "Play"
        if (::seekBar.isInitialized) {
            seekBar.isWavePlaying = playing
        }
    }

    private fun updateProgressUi() {
        if (items.getOrNull(currentIndex)?.isVideo != true) return
        val p = player ?: return
        val dur = p.duration
        val now = System.currentTimeMillis()
        val rawPos = p.currentPosition
        val pos = if (
            seekTargetMs >= 0L &&
            now < seekGuardUntilMs &&
            (p.playbackState == Player.STATE_BUFFERING || (rawPos == 0L && seekTargetMs > 2000L))
        ) {
            seekTargetMs
        } else {
            rawPos
        }
        if (dur > 0L && dur != C.TIME_UNSET) {
            durationView.text = formatMs(dur)
            if (!isScrubbing) {
                elapsedView.text = formatMs(pos)
                seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            }
        }
    }

    private fun updateTrackStatusLabels() {
        val p = player
        var activeSubName: String? = null
        var subCount = 0
        var activeAudioName: String? = null
        var audioCount = 0

        if (p != null) {
            var sIdx = 1
            var aIdx = 1
            for (g in p.currentTracks.groups) {
                if (g.type == C.TRACK_TYPE_TEXT) {
                    for (i in 0 until g.length) {
                        subCount++
                        val lbl = formatSubtitleTrackLabel(g.getTrackFormat(i), sIdx)
                        if (g.isTrackSelected(i)) activeSubName = lbl
                        sIdx++
                    }
                } else if (g.type == C.TRACK_TYPE_AUDIO) {
                    for (i in 0 until g.length) {
                        audioCount++
                        val fmt = g.getTrackFormat(i)
                        val lbl = (fmt.label ?: fmt.language ?: "Track $aIdx").trim()
                        if (g.isTrackSelected(i)) activeAudioName = lbl
                        aIdx++
                    }
                }
            }
        }

        val isSubActive = subtitlePrefEnabled && p?.trackSelectionParameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) != true
        if (::subtitleBtn.isInitialized) {
            val hasSelected = isSubActive && activeSubName != null
            subtitleBtn.imageTintList = ColorStateList.valueOf(
                if (hasSelected) Color.parseColor("#A6D957") else Color.parseColor("#F4F6F8")
            )
            subtitleBtn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (hasSelected) Color.parseColor("#243310") else Color.argb(204, 22, 25, 27))
            }
        }
        if (::subtitleMasterToggleBtn.isInitialized) {
            subtitleMasterToggleBtn.text = if (isSubActive) "ON" else "OFF"
            subtitleMasterToggleBtn.setTextColor(if (isSubActive) Color.parseColor("#111D04") else Color.parseColor("#F4F6F8"))
            subtitleMasterToggleBtn.background = GradientDrawable().apply {
                setColor(if (isSubActive) Color.parseColor("#A6D957") else Color.argb(50, 255, 255, 255))
                cornerRadius = dp(999).toFloat()
            }
        }
        if (::loopMenuLabel.isInitialized) {
            loopMenuLabel.text = if (isLoopEnabled) "Loop Play: On" else "Loop Play: Off"
            loopMenuLabel.setTextColor(if (isLoopEnabled) Color.parseColor("#A6D957") else Color.parseColor("#F4F6F8"))
        }
        if (::subtitleMenuLabel.isInitialized) {
            subtitleMenuLabel.text = when {
                !isSubActive -> "Subtitles: Off"
                activeSubName != null -> "Subtitles: $activeSubName"
                subCount > 0 -> "Subtitles: Ready ($subCount)"
                folderSubtitleEntries.isNotEmpty() -> "Subtitles: Folder (${folderSubtitleEntries.size})"
                else -> "Subtitles: None"
            }
        }
        if (::audioMenuLabel.isInitialized) {
            audioMenuLabel.text = when {
                activeAudioName != null -> "Audio: $activeAudioName"
                audioCount > 1 -> "Audio Track ($audioCount)"
                else -> "Audio Track"
            }
        }
        if (::speedMenuLabel.isInitialized) {
            speedMenuLabel.text = if (abs(currentSpeed - 1.0f) < 0.05f) {
                "Playback Speed (1x)"
            } else {
                "Playback Speed (${currentSpeed}x)"
            }
        }
    }

    private fun isLocalMediaPath(path: String): Boolean =
        path.startsWith("/") || path.startsWith("file://")

    private fun resumePrefKey(relPath: String): String {
        if (isLocalMediaPath(relPath)) return "local::$relPath"
        val scope = backendOrigin.trim().trimEnd('/').lowercase(Locale.ENGLISH)
        return if (scope.isNotEmpty()) "$scope::$relPath" else relPath
    }

    private fun syncResumeToBackendAsync(relPath: String, positionMs: Long, durationMs: Long) {
        if (isLocalMediaPath(relPath) || backendOrigin.isEmpty() || authToken.isEmpty()) return
        val posSec = (positionMs / 1000.0).coerceAtLeast(0.0)
        val durSec = (durationMs / 1000.0).coerceAtLeast(0.0)
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val payload = JSONObject().apply {
                    put("path", relPath)
                    put("position_sec", posSec)
                    put("duration_sec", durSec)
                }.toString()
                conn = (URL("$backendOrigin/api/v1/video/progress").openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    connectTimeout = 5000
                    readTimeout = 5000
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $authToken")
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                conn.responseCode
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }.apply { isDaemon = true }.start()
    }

    private fun clearResumeOnBackendAsync(relPath: String) {
        if (isLocalMediaPath(relPath) || backendOrigin.isEmpty() || authToken.isEmpty()) return
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val encPath = URLEncoder.encode(relPath, "UTF-8")
                conn = (URL("$backendOrigin/api/v1/video/progress?path=$encPath").openConnection() as HttpURLConnection).apply {
                    requestMethod = "DELETE"
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("Authorization", "Bearer $authToken")
                }
                conn.responseCode
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }.apply { isDaemon = true }.start()
    }

    private fun saveResumePosition() {
        val curItem = items.getOrNull(currentIndex) ?: return
        if (!curItem.isVideo) return
        val p = player ?: return
        val dur = p.duration
        val pos = p.currentPosition
        val rel = curItem.relativePath
        if (dur <= 120_000L || dur == C.TIME_UNSET) return
        val key = resumePrefKey(rel)
        val prefs = getSharedPreferences(RESUME_PREFS, MODE_PRIVATE)
        val editor = prefs.edit()
        if (key != rel) editor.remove(rel)
        if (pos in 5_000L..(dur * 95L / 100L)) {
            editor.putLong(key, pos)
        } else {
            editor.remove(key)
        }
        editor.apply()
        syncResumeToBackendAsync(rel, pos, dur)
    }

    private fun clearResumePosition(relPath: String) {
        val key = resumePrefKey(relPath)
        val editor = getSharedPreferences(RESUME_PREFS, MODE_PRIVATE).edit().remove(key)
        if (key != relPath) editor.remove(relPath)
        editor.apply()
        clearResumeOnBackendAsync(relPath)
    }

    private fun maybeRestoreResumePosition() {
        if (resumedOnceForTrack) return
        val curItem = items.getOrNull(currentIndex) ?: return
        if (!curItem.isVideo) return
        resumedOnceForTrack = true
        val p = player ?: return
        val dur = p.duration
        val rel = curItem.relativePath
        if (dur <= 120_000L || dur == C.TIME_UNSET) return
        val prefs = getSharedPreferences(RESUME_PREFS, MODE_PRIVATE)
        val key = resumePrefKey(rel)
        val scopedSaved = prefs.getLong(key, -1L)
        val saved = if (scopedSaved >= 0L) scopedSaved else prefs.getLong(rel, 0L)
        if (saved in 5_000L..(dur * 95L / 100L)) {
            seekTargetMs = saved
            seekGuardUntilMs = System.currentTimeMillis() + 1400L
            p.seekTo(saved)
            Toast.makeText(applicationContext, "Resumed at ${formatMs(saved)}", Toast.LENGTH_SHORT).show()
        }
        if (!isLocalMediaPath(rel) && backendOrigin.isNotEmpty() && authToken.isNotEmpty()) {
            val expectedPath = rel
            Thread {
                var conn: HttpURLConnection? = null
                try {
                    val encPath = URLEncoder.encode(expectedPath, "UTF-8")
                    conn = (URL("$backendOrigin/api/v1/video/progress?path=$encPath").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 5000
                        readTimeout = 5000
                        setRequestProperty("Authorization", "Bearer $authToken")
                    }
                    if (conn.responseCode in 200..299) {
                        val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                        val prog = JSONObject(body).optJSONObject("progress") ?: return@Thread
                        if (prog.optBoolean("completed", false)) return@Thread
                        val remoteMs = (prog.optDouble("position_sec", 0.0) * 1000.0).toLong()
                        if (remoteMs in 5_000L..(dur * 95L / 100L) && abs(remoteMs - saved) >= 5_000L) {
                            runOnUiThread {
                                val curEntry = items.getOrNull(currentIndex) ?: return@runOnUiThread
                                val pl = player ?: return@runOnUiThread
                                if (curEntry.relativePath != expectedPath) return@runOnUiThread
                                val curPos = pl.currentPosition
                                if (curPos < 15_000L || abs(curPos - saved) < 4_000L) {
                                    seekTargetMs = remoteMs
                                    seekGuardUntilMs = System.currentTimeMillis() + 1400L
                                    pl.seekTo(remoteMs)
                                    Toast.makeText(applicationContext, "Resumed at ${formatMs(remoteMs)}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
            }.apply { isDaemon = true }.start()
        }
    }

    private fun toggleOrientation() {
        isLandscapeLocked = !isLandscapeLocked
        requestedOrientation = if (isLandscapeLocked) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
    }

    private fun showSpeedDialog() {
        val speeds = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = arrayOf("0.5x", "0.75x", "1.0x (Normal)", "1.25x", "1.5x", "2.0x")
        val curIdx = speeds.indexOfFirst { abs(it - currentSpeed) < 0.05f }.coerceAtLeast(2)
        AlertDialog.Builder(this)
            .setTitle("Playback Speed")
            .setSingleChoiceItems(labels, curIdx) { dlg, which ->
                currentSpeed = speeds[which]
                player?.setPlaybackSpeed(currentSpeed)
                updateTrackStatusLabels()
                dlg.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toggleMasterSubtitles() {
        val p = player ?: return
        val currentlyOff = !subtitlePrefEnabled || p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        if (currentlyOff) {
            subtitlePrefEnabled = true
            autoSelectedTrackOnceForVideo = false
            saveSubtitlePrefs()
            p.trackSelectionParameters = p.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .setSelectUndeterminedTextLanguage(true)
                .setIgnoredTextSelectionFlags(0)
                .build()
            ensureBestSubtitleSelected(p.currentTracks)
            Toast.makeText(applicationContext, "Subtitles ON", Toast.LENGTH_SHORT).show()
        } else {
            subtitlePrefEnabled = false
            saveSubtitlePrefs()
            p.trackSelectionParameters = p.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            Toast.makeText(applicationContext, "Subtitles OFF", Toast.LENGTH_SHORT).show()
        }
        updateTrackStatusLabels()
        if (subtitleSheetVisible) populateSubtitleSheet()
    }

    private fun makeSubtitleRowView(title: String, subtitle: String?, selected: Boolean, enabled: Boolean, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(if (selected) Color.argb(55, 132, 204, 22) else Color.argb(22, 255, 255, 255))
                cornerRadius = dp(12).toFloat()
                if (selected) setStroke(dp(1), Color.parseColor("#84CC16"))
            }
            alpha = if (enabled) 1f else 0.45f
            isClickable = enabled
            if (enabled) setOnClickListener { onClick() }
        }
        val txtCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        txtCol.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (!subtitle.isNullOrBlank()) {
            txtCol.addView(TextView(this).apply {
                text = subtitle
                setTextColor(Color.argb(175, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        row.addView(txtCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (selected) {
            row.addView(TextView(this).apply {
                text = "Active"
                setTextColor(Color.parseColor("#A3E635"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), 0, 0, 0)
            })
        }
        return row
    }

    private fun populateSubtitleSheet() {
        val p = player ?: return
        val box = subtitleTrackListContainer
        box.removeAllViews()
        val isTextDisabled =
            !subtitlePrefEnabled || p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)

        val offRow = makeSubtitleRowView("Off (Disable Subtitles)", null, isTextDisabled, true) {
            subtitlePrefEnabled = false
            saveSubtitlePrefs()
            p.trackSelectionParameters = p.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            updateTrackStatusLabels()
            populateSubtitleSheet()
        }
        box.addView(offRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })

        var subIdx = 1
        for (g in p.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until g.length) {
                val fmt = g.getTrackFormat(i)
                val title = formatSubtitleTrackLabel(fmt, subIdx)
                val supported = g.isTrackSupported(i)
                val selected = !isTextDisabled && g.isTrackSelected(i)
                val subHint = if (!supported) "Unsupported bitmap/codec; load external .srt/.ass instead" else "Embedded / Loaded track"
                val groupRef = g
                val trackIdx = i
                val langCode = (fmt.language ?: "").trim()
                val row = makeSubtitleRowView(title, subHint, selected, supported) {
                    subtitlePrefEnabled = true
                    autoSelectedTrackOnceForVideo = true
                    if (langCode.isNotEmpty() && !langCode.equals("und", ignoreCase = true)) {
                        preferredSubLang = langCode
                    }
                    saveSubtitlePrefs()
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setSelectUndeterminedTextLanguage(true)
                        .setIgnoredTextSelectionFlags(0)
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .addOverride(TrackSelectionOverride(groupRef.mediaTrackGroup, trackIdx))
                        .build()
                    updateTrackStatusLabels()
                    populateSubtitleSheet()
                }
                box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                })
                subIdx++
            }
        }

        if (subIdx == 1) {
            box.addView(TextView(this).apply {
                text = "No embedded subtitle tracks in this video."
                setTextColor(Color.argb(165, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(4), dp(4), dp(4), dp(8))
            })
        }

        if (folderSubtitlesLoading) {
            box.addView(TextView(this).apply {
                text = "Checking folder for matching subtitle files..."
                setTextColor(Color.argb(175, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(4), dp(6), dp(4), dp(4))
            })
        } else if (folderSubtitleEntries.isNotEmpty()) {
            box.addView(TextView(this).apply {
                text = "FROM THIS FOLDER"
                setTextColor(Color.argb(160, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(4), dp(8), dp(4), dp(6))
            })
            for (entry in folderSubtitleEntries) {
                val isLoaded = attachedSidecarRelPath == entry.relativePath && !isTextDisabled
                val row = makeSubtitleRowView(entry.name, "Tap to load from server folder", isLoaded, true) {
                    attachedSidecarRelPath = entry.relativePath
                    val mime = guessSubtitleMimeType(entry.name) ?: MimeTypes.APPLICATION_SUBRIP
                    val encSub = URLEncoder.encode(entry.relativePath, "UTF-8")
                    val subUrl = "$backendOrigin/api/v1/storage/stream?path=$encSub&full_range=1"
                    setSubtitleSheetVisible(false)
                    attachExternalSubtitle(Uri.parse(subUrl), entry.name, mime)
                }
                box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                })
            }
        }
    }

    private fun showSubtitleDialog() {
        setSubtitleSheetVisible(true)
    }

    private fun showAudioTracksDialog() {
        val p = player ?: return
        val groups = p.currentTracks.groups
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        var checkedIdx = 0
        var audioIdx = 1

        for (g in groups) {
            if (g.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until g.length) {
                val fmt = g.getTrackFormat(i)
                val lang = fmt.language ?: "und"
                val baseLbl = fmt.label ?: if (lang != "und") lang else "Audio $audioIdx"
                if (g.isTrackSelected(i)) checkedIdx = labels.size
                labels.add(baseLbl)
                val groupRef = g
                val trackIdx = i
                actions.add {
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        .addOverride(TrackSelectionOverride(groupRef.mediaTrackGroup, trackIdx))
                        .build()
                    audioMenuLabel.text = "Audio: $baseLbl"
                    Toast.makeText(applicationContext, "Audio: $baseLbl", Toast.LENGTH_SHORT).show()
                }
                audioIdx++
            }
        }

        if (labels.isEmpty()) {
            Toast.makeText(applicationContext, "No audio tracks detected", Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Audio Track")
            .setSingleChoiceItems(labels.toTypedArray(), checkedIdx) { dlg, which ->
                actions[which].invoke()
                dlg.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun discoverFolderSubtitlesForCurrentVideo(forceRefresh: Boolean) {
        val item = items.getOrNull(currentIndex) ?: return
        if (!item.isVideo) return
        val parentDir = if (item.relativePath.contains('/')) {
            item.relativePath.substringBeforeLast('/')
        } else {
            ""
        }
        val videoBase = item.name.substringBeforeLast('.').lowercase(Locale.ENGLISH)
        folderSubtitlesLoading = true
        if (subtitleSheetVisible) populateSubtitleSheet()
        Thread {
            var conn: HttpURLConnection? = null
            val found = mutableListOf<VideoEntry>()
            try {
                val encDir = URLEncoder.encode(parentDir, "UTF-8")
                conn = (URL("$backendOrigin/api/v1/storage/browse-files?path=$encDir").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    requestMethod = "GET"
                    if (authToken.isNotEmpty()) setRequestProperty("Authorization", "Bearer $authToken")
                }
                if (conn.responseCode in 200..299) {
                    val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                    val rootObj = JSONObject(body)
                    val jsonItems = rootObj.optJSONArray("items") ?: JSONArray()
                    for (i in 0 until jsonItems.length()) {
                        val o = jsonItems.optJSONObject(i) ?: continue
                        if (o.optBoolean("is_dir", false)) continue
                        val name = o.optString("name", "").trim()
                        val rel = o.optString("relative_path", "").trim()
                        val ext = o.optString("extension", "").lowercase(Locale.ENGLISH).ifEmpty {
                            if (name.contains('.')) ".${name.substringAfterLast('.').lowercase(Locale.ENGLISH)}" else ""
                        }
                        if (rel.isNotEmpty() && ext in SUBTITLE_EXTS) {
                            found.add(VideoEntry(name = name, relativePath = rel))
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
            found.sortBy { entry ->
                val subBase = entry.name.substringBeforeLast('.').lowercase(Locale.ENGLISH)
                when {
                    subBase == videoBase -> 0
                    subBase.startsWith("$videoBase.") -> 1
                    else -> 2
                }
            }
            runOnUiThread {
                if (items.getOrNull(currentIndex)?.relativePath != item.relativePath) return@runOnUiThread
                folderSubtitlesLoading = false
                folderSubtitleEntries.clear()
                folderSubtitleEntries.addAll(found)
                player?.currentTracks?.let { maybeAutoAttachMatchingSidecar(it) }
                updateTrackStatusLabels()
                if (subtitleSheetVisible) populateSubtitleSheet()
                if (forceRefresh && found.isEmpty()) {
                    Toast.makeText(applicationContext, "No subtitle files (.srt/.vtt/.ass) in this folder", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun enterPipMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val sz = player?.videoSize
            val w = sz?.width ?: 16
            val h = sz?.height ?: 9
            val ratio = if (w > 0 && h > 0) {
                val f = w.toFloat() / h.toFloat()
                when {
                    f < 0.45f -> Rational(9, 16)
                    f > 2.35f -> Rational(21, 9)
                    else -> Rational(w, h)
                }
            } else {
                Rational(16, 9)
            }
            val params = PictureInPictureParams.Builder().setAspectRatio(ratio).build()
            enterPictureInPictureMode(params)
        } catch (_: Exception) {
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && player?.isPlaying == true) {
            enterPipMode()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            subtitleSheetVisible = false
            subtitleSheetBackdrop.visibility = View.GONE
            controlsOverlay.visibility = View.GONE
            hudPill.visibility = View.GONE
            seekHudLayout.visibility = View.GONE
            speedBoostPill.visibility = View.GONE
        } else {
            setControlsVisible(true)
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (infoSheetVisible) {
            setInfoSheetVisible(false)
            return
        }
        if (subtitleSheetVisible) {
            setSubtitleSheetVisible(false)
            return
        }
        if (moreMenuVisible) {
            setMoreMenuVisible(false)
            return
        }
        animateExitAndFinish()
    }

    private fun buildPhotoBottomBar() {
        photoBottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isFocusable = false
            setPadding(dp(16), dp(12), dp(16), dp(22))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.argb(232, 13, 15, 16), Color.TRANSPARENT)
            )
            visibility = View.GONE
        }

        filmstripAdapter = FilmstripAdapter()
        filmstripRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@NativeVideoPlayerActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = filmstripAdapter
            clipToPadding = false
            setPadding(dp(4), dp(2), dp(4), dp(10))
            visibility = if (items.size > 1) View.VISIBLE else View.GONE
        }
        photoBottomBar.addView(
            filmstripRecycler,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(66))
        )

        photoActionDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(228, 22, 25, 27))
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), Color.argb(22, 255, 255, 255))
            }
        }

        val btnLp = LinearLayout.LayoutParams(dp(46), dp(46)).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        }
        photoShareBtn = makeIconButton(R.drawable.ic_vp_share, "Share", sizeDp = 46, padDp = 11, bgColor = Color.TRANSPARENT) {
            shareActiveMedia()
        }
        photoDownloadBtn = makeIconButton(R.drawable.ic_vp_download, "Save to Device", sizeDp = 46, padDp = 11, bgColor = Color.TRANSPARENT) {
            downloadActivePhotoToDevice()
        }
        photoInfoBtn = makeIconButton(R.drawable.ic_vp_info, "Info / EXIF", sizeDp = 46, padDp = 11, bgColor = Color.TRANSPARENT) {
            setInfoSheetVisible(true)
        }
        photoDesktopBtn = makeIconButton(R.drawable.ic_vp_desktop, "Open on Desktop", sizeDp = 46, padDp = 11, bgColor = Color.TRANSPARENT) {
            triggerContinueOnDesktop()
        }
        photoDeleteBtn = makeIconButton(R.drawable.ic_vp_trash, "Delete", sizeDp = 46, padDp = 11, bgColor = Color.TRANSPARENT, iconTint = Color.parseColor("#FCA5A5")) {
            handlePhotoDeleteTap()
        }

        photoActionDock.addView(photoShareBtn, btnLp)
        photoActionDock.addView(photoDownloadBtn, btnLp)
        photoActionDock.addView(photoInfoBtn, btnLp)
        photoActionDock.addView(photoDesktopBtn, btnLp)
        photoActionDock.addView(photoDeleteBtn, btnLp)

        photoBottomBar.addView(
            photoActionDock,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        controlsOverlay.addView(
            photoBottomBar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )
    }

    private inner class FilmstripThumbHolder(
        val box: FrameLayout,
        val img: ImageView,
        val badge: ImageView
    ) : RecyclerView.ViewHolder(box)

    private inner class FilmstripAdapter : RecyclerView.Adapter<FilmstripThumbHolder>() {
        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FilmstripThumbHolder {
            val box = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(dp(52), dp(52)).apply {
                    marginEnd = dp(8)
                }
                setPadding(dp(2), dp(2), dp(2), dp(2))
            }
            val img = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1F2326"))
                    cornerRadius = dp(9).toFloat()
                }
            }
            val badge = ImageView(parent.context).apply {
                setImageResource(R.drawable.ic_vp_play)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                setPadding(dp(3), dp(3), dp(3), dp(3))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(170, 13, 15, 16))
                }
                visibility = View.GONE
            }
            box.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            box.addView(badge, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            return FilmstripThumbHolder(box, img, badge)
        }

        override fun onBindViewHolder(holder: FilmstripThumbHolder, position: Int) {
            val item = items[position]
            val active = position == currentIndex
            holder.box.background = GradientDrawable().apply {
                setColor(Color.parseColor("#16191B"))
                cornerRadius = dp(11).toFloat()
                setStroke(dp(if (active) 2 else 0), if (active) Color.parseColor("#A6D957") else Color.TRANSPARENT)
            }
            holder.badge.visibility = if (item.isVideo) View.VISIBLE else View.GONE
            MediaPhotoLoader.loadInto(holder.box.context, holder.img, item, backendOrigin, authToken, sizeHint = 256, onFinished = null)
            holder.box.setOnClickListener {
                val idx = holder.bindingAdapterPosition
                if (idx in items.indices && idx != currentIndex) {
                    viewPager.setCurrentItem(idx, true)
                }
            }
        }
    }

    private fun buildInfoSheetUi() {
        infoSheetBackdrop = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            visibility = View.GONE
            setOnClickListener { setInfoSheetVisible(false) }
        }
        infoSheetCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(18), dp(12), dp(18), dp(24))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D0F10"))
                cornerRadii = floatArrayOf(
                    dp(28).toFloat(), dp(28).toFloat(),
                    dp(28).toFloat(), dp(28).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }
        val handle = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.argb(60, 255, 255, 255))
                cornerRadius = dp(999).toFloat()
            }
        }
        infoSheetCard.addView(handle, LinearLayout.LayoutParams(dp(40), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(14)
        })
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val heading = TextView(this).apply {
            text = "Media Info & EXIF"
            setTextColor(Color.parseColor("#F4F6F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val closeBtn = makeIconButton(R.drawable.ic_mp_close, "Close", sizeDp = 38, padDp = 9) {
            setInfoSheetVisible(false)
        }
        header.addView(heading, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(closeBtn)
        infoSheetCard.addView(header)

        val scroll = ScrollView(this)
        infoSheetBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(infoSheetBody)
        val maxScrollH = (resources.displayMetrics.heightPixels * 0.58f).toInt().coerceIn(dp(220), dp(520))
        infoSheetCard.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxScrollH))

        infoSheetBackdrop.addView(
            infoSheetCard,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )
        rootFrame.addView(
            infoSheetBackdrop,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    private fun addInfoRow(container: LinearLayout, key: String, value: String) {
        if (value.isBlank()) return
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
        }
        val kView = TextView(this).apply {
            text = key
            setTextColor(Color.argb(150, 244, 246, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        val vView = TextView(this).apply {
            text = value
            setTextColor(Color.parseColor("#F4F6F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.END
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        row.addView(kView, LinearLayout.LayoutParams(dp(100), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.addView(vView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(row)
    }

    private fun formatFileSizeReadable(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.2f MB", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.1f KB", kb)
            else -> "$bytes B"
        }
    }

    private fun populateInfoSheet(item: MediaViewerItem) {
        infoSheetBody.removeAllViews()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#16191B"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.argb(18, 255, 255, 255))
            }
        }
        addInfoRow(card, "Name", item.name)
        addInfoRow(card, "Size", formatFileSizeReadable(item.size))
        addInfoRow(card, "Path", item.relativePath)
        infoSheetBody.addView(card)

        val isLocal = item.isLocal || isLocalMediaPath(item.relativePath)
        if (isLocal) {
            Thread {
                val f = if (item.relativePath.startsWith("file://")) java.io.File(Uri.parse(item.relativePath).path ?: "") else java.io.File(item.relativePath)
                if (!f.exists()) return@Thread
                val exifRows = mutableListOf<Pair<String, String>>()
                try {
                    val exif = ExifInterface(f.absolutePath)
                    val w = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                    val h = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                    if (w > 0 && h > 0) exifRows.add("Dimensions" to "${w} x ${h}")
                    val make = exif.getAttribute(ExifInterface.TAG_MAKE) ?: ""
                    val model = exif.getAttribute(ExifInterface.TAG_MODEL) ?: ""
                    val cam = "$make $model".trim()
                    if (cam.isNotEmpty()) exifRows.add("Camera" to cam)
                    exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.let { exifRows.add("Taken" to it) }
                    exif.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)?.let { exifRows.add("ISO" to it) }
                    exif.getAttribute(ExifInterface.TAG_F_NUMBER)?.let { exifRows.add("Aperture" to "f/$it") }
                } catch (_: Exception) {}
                runOnUiThread {
                    if (!infoSheetVisible) return@runOnUiThread
                    exifRows.forEach { (k, v) -> addInfoRow(card, k, v) }
                }
            }.start()
            return
        }

        Thread {
            var conn: HttpURLConnection? = null
            try {
                val enc = URLEncoder.encode(item.relativePath, "UTF-8")
                conn = (URL("$backendOrigin/api/v1/storage/info?path=$enc").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    requestMethod = "GET"
                    if (authToken.isNotEmpty()) setRequestProperty("Authorization", "Bearer $authToken")
                }
                if (conn.responseCode !in 200..299) return@Thread
                val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                val info = JSONObject(body)
                val extra = mutableListOf<Pair<String, String>>()
                val w = info.optInt("width", 0)
                val h = info.optInt("height", 0)
                if (w > 0 && h > 0) extra.add("Dimensions" to "$w x $h")
                info.optString("mime_type", "").takeIf { it.isNotBlank() }?.let { extra.add("Type" to it) }
                val rawTaken = info.opt("taken_at")
                if (rawTaken != null && rawTaken != JSONObject.NULL) {
                    val s = rawTaken.toString().trim()
                    val num = s.toLongOrNull()
                    val formatted = if (num != null && num > 0L) {
                        val ms = if (num < 10_000_000_000L) num * 1000L else num
                        try { SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()).format(Date(ms)) } catch (_: Exception) { s }
                    } else s
                    if (formatted.isNotBlank()) extra.add("Taken" to formatted)
                }
                info.optString("location_name", "").takeIf { it.isNotBlank() }?.let { extra.add("Location" to it) }
                val cam = "${info.optString("camera_make", "")} ${info.optString("camera_model", "")}".trim()
                if (cam.isNotEmpty()) extra.add("Camera" to cam)
                info.optString("lens_model", "").takeIf { it.isNotBlank() }?.let { extra.add("Lens" to it) }
                val expParts = mutableListOf<String>()
                if (!info.isNull("f_number")) expParts.add("f/${info.opt("f_number")}")
                if (!info.isNull("exposure_time")) expParts.add("${info.optString("exposure_time")}s")
                if (!info.isNull("iso")) expParts.add("ISO ${info.opt("iso")}")
                if (!info.isNull("focal_length")) expParts.add("${info.opt("focal_length")}mm")
                if (expParts.isNotEmpty()) extra.add("EXIF" to expParts.joinToString(" · "))
                runOnUiThread {
                    if (!infoSheetVisible || items.getOrNull(currentIndex)?.relativePath != item.relativePath) return@runOnUiThread
                    extra.forEach { (k, v) -> addInfoRow(card, k, v) }
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }.start()
    }

    private fun downloadActivePhotoToDevice() {
        val item = items.getOrNull(currentIndex) ?: return
        if (item.isLocal || isLocalMediaPath(item.relativePath)) return
        showHud("Saving ${item.name}...")
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val enc = URLEncoder.encode(item.relativePath, "UTF-8")
                conn = (URL("$backendOrigin/api/v1/storage/download?path=$enc").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 30000
                    requestMethod = "GET"
                    if (authToken.isNotEmpty()) setRequestProperty("Authorization", "Bearer $authToken")
                }
                if (conn.responseCode !in 200..299) {
                    runOnUiThread { Toast.makeText(applicationContext, "Download failed", Toast.LENGTH_SHORT).show() }
                    return@Thread
                }
                val buf = ByteArray(64 * 1024)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, item.name)
                        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/My-Server")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    if (uri == null) {
                        runOnUiThread { Toast.makeText(applicationContext, "Save failed", Toast.LENGTH_SHORT).show() }
                        return@Thread
                    }
                    try {
                        conn.inputStream.use { inp ->
                            contentResolver.openOutputStream(uri)?.use { out ->
                                while (true) {
                                    val n = inp.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                }
                                out.flush()
                            } ?: throw java.io.IOException("Could not open output stream")
                        }
                        val doneVals = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                        contentResolver.update(uri, doneVals, null, null)
                    } catch (e: Exception) {
                        try { contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                        throw e
                    }
                } else {
                    val dir = java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "My-Server")
                    if (!dir.exists()) dir.mkdirs()
                    val outFile = java.io.File(dir, item.name)
                    try {
                        conn.inputStream.use { inp ->
                            java.io.FileOutputStream(outFile).use { out ->
                                while (true) {
                                    val n = inp.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                }
                                out.flush()
                            }
                        }
                    } catch (e: Exception) {
                        try { outFile.delete() } catch (_: Exception) {}
                        throw e
                    }
                }
                runOnUiThread { showHud("Saved to Pictures/My-Server") }
            } catch (_: Exception) {
                runOnUiThread { Toast.makeText(applicationContext, "Save failed", Toast.LENGTH_SHORT).show() }
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }.start()
    }

    private fun shareActiveMedia() {
        val item = items.getOrNull(currentIndex) ?: return
        val isLocal = item.isLocal || isLocalMediaPath(item.relativePath)
        if (!isLocal) showHud("Preparing share...")
        Thread {
            try {
                val shareFile: java.io.File = if (isLocal) {
                    val p = if (item.relativePath.startsWith("file://")) Uri.parse(item.relativePath).path ?: "" else item.relativePath
                    java.io.File(p)
                } else {
                    val dir = java.io.File(cacheDir, "media_viewer_share")
                    if (!dir.exists()) dir.mkdirs()
                    val safeName = item.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    val out = java.io.File(dir, safeName)
                    val enc = URLEncoder.encode(item.relativePath, "UTF-8").replace("+", "%20")
                    val conn = (URL("$backendOrigin/api/v1/storage/download?path=$enc").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 10000
                        readTimeout = 30000
                        requestMethod = "GET"
                        if (authToken.isNotEmpty()) setRequestProperty("Authorization", "Bearer $authToken")
                    }
                    try {
                        if (conn.responseCode !in 200..299) {
                            runOnUiThread { Toast.makeText(applicationContext, "Could not prepare share (HTTP ${conn.responseCode})", Toast.LENGTH_SHORT).show() }
                            return@Thread
                        }
                        conn.inputStream.use { input -> java.io.FileOutputStream(out).use { input.copyTo(it) } }
                    } finally {
                        conn.disconnect()
                    }
                    out
                }
                if (!shareFile.exists() || shareFile.length() <= 0L) {
                    runOnUiThread { Toast.makeText(applicationContext, "Could not prepare share", Toast.LENGTH_SHORT).show() }
                    return@Thread
                }
                val uri = FileProvider.getUriForFile(this, "${packageName}.myserverfileprovider", shareFile)
                SelfShareUriGuard.authorize(uri)
                val ext = shareFile.extension.lowercase(Locale.ROOT)
                val mappedMime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                val mime = when {
                    !mappedMime.isNullOrBlank() -> mappedMime
                    ext == "heic" || ext == "heif" -> "image/heic"
                    item.isVideo -> "video/*"
                    else -> "image/*"
                }
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = android.content.ClipData.newRawUri(item.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(sendIntent, "Share ${item.name}").apply {
                    clipData = android.content.ClipData.newRawUri(item.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runOnUiThread {
                    startActivity(chooser)
                }
            } catch (e: Exception) {
                android.util.Log.e("MyServerShare", "shareActiveMedia failed", e)
                val detail = e.message?.take(60)?.let { " ($it)" } ?: ""
                runOnUiThread { Toast.makeText(applicationContext, "Share failed$detail", Toast.LENGTH_SHORT).show() }
            }
        }.start()
    }

    private fun handlePhotoDeleteTap() {
        val item = items.getOrNull(currentIndex) ?: return
        val now = System.currentTimeMillis()
        if (deleteArmedPath != item.relativePath || now > deleteArmedUntilMs) {
            deleteArmedPath = item.relativePath
            deleteArmedUntilMs = now + 3000L
            showHud("Tap Delete again to confirm")
            return
        }
        deleteArmedPath = ""
        deleteArmedUntilMs = 0L
        val targetPath = item.relativePath
        val targetIdx = currentIndex
        val isLocal = item.isLocal || isLocalMediaPath(targetPath)
        Thread {
            var ok = false
            if (isLocal) {
                try {
                    val p = if (targetPath.startsWith("file://")) Uri.parse(targetPath).path ?: "" else targetPath
                    ok = java.io.File(p).delete()
                } catch (_: Exception) {}
            } else {
                var conn: HttpURLConnection? = null
                try {
                    val payload = JSONObject().apply {
                        put("path", targetPath)
                        put("permanent", false)
                    }.toString().toByteArray(Charsets.UTF_8)
                    conn = (URL("$backendOrigin/api/v1/storage/delete").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 10000
                        readTimeout = 15000
                        requestMethod = "POST"
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        if (authToken.isNotEmpty()) setRequestProperty("Authorization", "Bearer $authToken")
                        setFixedLengthStreamingMode(payload.size)
                        outputStream.use { it.write(payload) }
                    }
                    ok = conn.responseCode in 200..299
                } catch (_: Exception) {
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
            }
            runOnUiThread {
                if (!ok) {
                    Toast.makeText(applicationContext, "Delete failed", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val remIdx = items.indexOfFirst { it.relativePath == targetPath }
                if (remIdx >= 0) {
                    items.removeAt(remIdx)
                    pagerAdapter.notifyDataSetChanged()
                    if (::filmstripAdapter.isInitialized) filmstripAdapter.notifyDataSetChanged()
                }
                try { MediaViewerSessionStore.onItemDeletedListener?.invoke(targetPath) } catch (_: Exception) {}
                showHud(if (isLocal) "Deleted permanently" else "Moved to Trash")
                if (items.isEmpty()) {
                    finish()
                } else {
                    val nextIdx = targetIdx.coerceIn(0, items.size - 1)
                    viewPager.setCurrentItem(nextIdx, false)
                    handlePageSelected(nextIdx, isInitial = true)
                }
            }
        }.start()
    }

    private data class DesktopTargetEntry(
        val deviceId: String,
        val deviceName: String,
        val ownerUsername: String,
        val isOwnAccount: Boolean
    )

    private fun triggerContinueOnDesktop() {
        val item = items.getOrNull(currentIndex) ?: return
        if (isLocalMediaPath(item.relativePath)) return
        val startSec = if (item.isVideo) ((player?.currentPosition ?: 0L) / 1000L).coerceAtLeast(0L) else 0L
        if (item.isVideo) {
            player?.pause()
            updatePlayPauseButton()
            saveResumePosition()
        }

        Thread {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$backendOrigin/api/v1/storage/desktop-targets?include_cross_account=1").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    requestMethod = "GET"
                    if (authToken.isNotEmpty()) setRequestProperty("Authorization", "Bearer $authToken")
                }
                if (conn.responseCode !in 200..299) {
                    throw IllegalStateException("HTTP ${conn.responseCode}")
                }
                val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                val rootObj = JSONObject(body)
                val ownDevices = mutableListOf<DesktopTargetEntry>()
                val otherByOwner = linkedMapOf<String, MutableList<DesktopTargetEntry>>()

                val ownArr = rootObj.optJSONArray("own_devices")
                val otherArr = rootObj.optJSONArray("other_accounts")
                if (ownArr != null || otherArr != null) {
                    if (ownArr != null) {
                        for (i in 0 until ownArr.length()) {
                            val o = ownArr.optJSONObject(i) ?: continue
                            val id = o.optString("device_id", "").trim()
                            val nm = o.optString("device_name", id).trim().ifEmpty { id }
                            if (id.isNotEmpty()) ownDevices.add(DesktopTargetEntry(id, nm, "", true))
                        }
                    }
                    if (otherArr != null) {
                        for (i in 0 until otherArr.length()) {
                            val acc = otherArr.optJSONObject(i) ?: continue
                            val uname = acc.optString("username", "").trim()
                            val devs = acc.optJSONArray("devices") ?: continue
                            val list = mutableListOf<DesktopTargetEntry>()
                            for (j in 0 until devs.length()) {
                                val d = devs.optJSONObject(j) ?: continue
                                val did = d.optString("device_id", "").trim()
                                val dnm = d.optString("device_name", did).trim().ifEmpty { did }
                                if (did.isNotEmpty()) list.add(DesktopTargetEntry(did, dnm, uname, false))
                            }
                            if (uname.isNotEmpty() && list.isNotEmpty()) otherByOwner[uname] = list
                        }
                    }
                } else {
                    val arr = rootObj.optJSONArray("targets") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("device_id", "").trim()
                        val nm = o.optString("device_name", id).trim().ifEmpty { id }
                        val owner = o.optString("owner_username", "").trim()
                        val isOwn = o.optBoolean("is_own_account", true)
                        if (id.isNotEmpty()) {
                            if (isOwn) {
                                ownDevices.add(DesktopTargetEntry(id, nm, owner, true))
                            } else if (owner.isNotEmpty()) {
                                otherByOwner.getOrPut(owner) { mutableListOf() }
                                    .add(DesktopTargetEntry(id, nm, owner, false))
                            }
                        }
                    }
                }

                runOnUiThread {
                    if (ownDevices.isEmpty() && otherByOwner.isEmpty()) {
                        Toast.makeText(applicationContext, "No Desktop connected", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    showDesktopTargetBottomSheet(
                        title = "Open on Desktop",
                        subtitle = item.name,
                        ownDevices = ownDevices,
                        otherByOwner = otherByOwner,
                        onPickOwn = { d ->
                            dispatchDesktopContinue(item.relativePath, d.deviceId, d.deviceName, startSec, "")
                        },
                        onPickOther = { owner, devs ->
                            if (devs.size == 1) {
                                confirmCrossDesktopSend(item.relativePath, devs[0], startSec)
                            } else {
                                showDesktopTargetBottomSheet(
                                    title = "@$owner Devices",
                                    subtitle = item.name,
                                    ownDevices = emptyList(),
                                    otherByOwner = mapOf(owner to devs),
                                    expandAll = true,
                                    onPickOwn = {},
                                    onPickOther = { _, _ -> },
                                    onPickSingleOther = { d ->
                                        confirmCrossDesktopSend(item.relativePath, d, startSec)
                                    }
                                )
                            }
                        }
                    )
                }
            } catch (_: Exception) {
                runOnUiThread {
                    Toast.makeText(applicationContext, "Could not reach Desktop", Toast.LENGTH_SHORT).show()
                }
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }.start()
    }

    private fun showDesktopTargetBottomSheet(
        title: String,
        subtitle: String,
        ownDevices: List<DesktopTargetEntry>,
        otherByOwner: Map<String, List<DesktopTargetEntry>>,
        expandAll: Boolean = false,
        onPickOwn: (DesktopTargetEntry) -> Unit,
        onPickOther: (String, List<DesktopTargetEntry>) -> Unit,
        onPickSingleOther: ((DesktopTargetEntry) -> Unit)? = null
    ) {
        val dlg = android.app.Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(22))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D0F10"))
                cornerRadii = floatArrayOf(
                    dp(28).toFloat(), dp(28).toFloat(),
                    dp(28).toFloat(), dp(28).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }
        // Drag handle
        root.addView(View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.argb(56, 255, 255, 255))
                cornerRadius = dp(999).toFloat()
            }
        }, LinearLayout.LayoutParams(dp(40), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(12)
        })

        val totalCount = ownDevices.size + otherByOwner.values.sumOf { it.size }
        val hdr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleWrap.addView(TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#F4F6F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        titleWrap.addView(TextView(this).apply {
            text = totalCount.toString()
            setTextColor(Color.parseColor("#EEF8D8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = dotoTypeface
            fontFeatureSettings = "tnum"
            setPadding(dp(9), dp(3), dp(9), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#243310"))
                cornerRadius = dp(999).toFloat()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
        })
        hdr.addView(titleWrap, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        hdr.addView(TextView(this).apply {
            text = "\u2715"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#F4F6F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1F2326"))
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), Color.argb(20, 255, 255, 255))
            }
            setOnClickListener { dlg.dismiss() }
        }, LinearLayout.LayoutParams(dp(38), dp(38)))
        root.addView(hdr)

        // File banner card
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#16191B"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.argb(20, 255, 255, 255))
            }
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_vp_desktop)
                setColorFilter(Color.parseColor("#A6D957"))
                setPadding(dp(9), dp(9), dp(9), dp(9))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#243310"))
                    cornerRadius = dp(12).toFloat()
                }
            }, LinearLayout.LayoutParams(dp(38), dp(38)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = subtitle.ifEmpty { "Media file" }
                    setTextColor(Color.parseColor("#F4F6F8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(TextView(context).apply {
                    text = "Choose a target Desktop"
                    setTextColor(Color.parseColor("#9BA3AB"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
            })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
            bottomMargin = dp(10)
        })

        fun addDeviceRow(container: LinearLayout, primary: String, badgeText: String, isOnline: Boolean, onClick: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#16191B"))
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), Color.argb(20, 255, 255, 255))
                }
                setOnClickListener {
                    dlg.dismiss()
                    onClick()
                }
            }
            row.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_vp_desktop)
                setColorFilter(Color.parseColor(if (isOnline) "#A6D957" else "#9BA3AB"))
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isOnline) "#243310" else "#1F2326"))
                    cornerRadius = dp(12).toFloat()
                }
            }, LinearLayout.LayoutParams(dp(36), dp(36)))
            row.addView(TextView(this).apply {
                text = primary
                setTextColor(Color.parseColor("#F4F6F8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(8)
            })
            row.addView(TextView(this).apply {
                text = badgeText
                setTextColor(Color.parseColor(if (isOnline) "#EEF8D8" else "#9BA3AB"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(9), dp(4), dp(9), dp(4))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (isOnline) "#243310" else "#1F2326"))
                    cornerRadius = dp(999).toFloat()
                }
            })
            container.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }

        val listWrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (ownDevices.isNotEmpty()) {
            listWrap.addView(TextView(this).apply {
                text = "MY DEVICES"
                setTextColor(Color.parseColor("#9BA3AB"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.06f
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            })
            for (d in ownDevices) {
                addDeviceRow(listWrap, d.deviceName, "● Online", true) { onPickOwn(d) }
            }
        }
        if (otherByOwner.isNotEmpty()) {
            listWrap.addView(TextView(this).apply {
                text = "OTHER ACCOUNTS"
                setTextColor(Color.parseColor("#9BA3AB"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.06f
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = if (ownDevices.isNotEmpty()) dp(6) else 0
                bottomMargin = dp(6)
            })
            for ((owner, devs) in otherByOwner) {
                if (expandAll && onPickSingleOther != null) {
                    for (d in devs) {
                        addDeviceRow(listWrap, d.deviceName, "Approval", false) { onPickSingleOther(d) }
                    }
                } else {
                    val primary = if (devs.size == 1) "@$owner · ${devs[0].deviceName}" else "@$owner"
                    val badge = if (devs.size == 1) "Approval" else "${devs.size} devices ›"
                    addDeviceRow(listWrap, primary, badge, false) { onPickOther(owner, devs) }
                }
            }
        }
        val scroll = ScrollView(this).apply { addView(listWrap) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(TextView(this).apply {
            text = "Cancel"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#F4F6F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1F2326"))
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), Color.argb(20, 255, 255, 255))
            }
            setOnClickListener { dlg.dismiss() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
            topMargin = dp(8)
        })

        dlg.setContentView(root)
        dlg.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dlg.show()
    }

    private fun confirmCrossDesktopSend(relPath: String, target: DesktopTargetEntry, startSec: Long) {
        val dlg = android.app.Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(22))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D0F10"))
                cornerRadii = floatArrayOf(
                    dp(28).toFloat(), dp(28).toFloat(),
                    dp(28).toFloat(), dp(28).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }
        root.addView(View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.argb(56, 255, 255, 255))
                cornerRadius = dp(999).toFloat()
            }
        }, LinearLayout.LayoutParams(dp(40), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(12)
        })
        root.addView(TextView(this).apply {
            text = "Send to Other Account"
            setTextColor(Color.parseColor("#F4F6F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "Send video to ${target.deviceName} (@${target.ownerUsername})? The recipient has 60 seconds to approve."
            setTextColor(Color.parseColor("#9BA3AB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#16191B"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.argb(20, 255, 255, 255))
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
            bottomMargin = dp(14)
        })
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(TextView(this).apply {
            text = "Cancel"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#F4F6F8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1F2326"))
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), Color.argb(20, 255, 255, 255))
            }
            setOnClickListener { dlg.dismiss() }
        }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
        btnRow.addView(TextView(this).apply {
            text = "Send Request"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#111D04"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#A6D957"))
                cornerRadius = dp(999).toFloat()
            }
            setOnClickListener {
                dlg.dismiss()
                dispatchDesktopContinue(relPath, target.deviceId, target.deviceName, startSec, target.ownerUsername)
            }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        root.addView(btnRow)
        dlg.setContentView(root)
        dlg.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dlg.show()
    }

    private fun dispatchDesktopContinue(
        relPath: String,
        deviceId: String,
        deviceName: String,
        startSec: Long,
        targetUsername: String = ""
    ) {
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val payload = JSONObject().apply {
                    put("path", relPath)
                    put("device_id", deviceId)
                    put("start_seconds", startSec)
                    if (targetUsername.isNotEmpty()) put("target_username", targetUsername)
                }.toString().toByteArray(Charsets.UTF_8)
                conn = (URL("$backendOrigin/api/v1/storage/open-on-desktop").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 10000
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    if (authToken.isNotEmpty()) setRequestProperty("Authorization", "Bearer $authToken")
                    setFixedLengthStreamingMode(payload.size)
                    outputStream.use { it.write(payload) }
                }
                val ok = conn.responseCode in 200..299
                val respText = if (ok) BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() } else "{}"
                val obj = if (ok) JSONObject(respText) else JSONObject()
                val delivered = obj.optInt("delivered", 0)
                val pendingApproval = obj.optBoolean("pending_approval", false)
                runOnUiThread {
                    val msg = when {
                        !ok -> "Desktop request failed"
                        pendingApproval -> "Waiting for $deviceName to approve (60s)..."
                        delivered > 0 -> "Continuing on $deviceName at ${formatMs(startSec * 1000L)}"
                        else -> "Desktop is not connected"
                    }
                    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                }
            } catch (_: Exception) {
                runOnUiThread {
                    Toast.makeText(applicationContext, "Failed to send to Desktop", Toast.LENGTH_SHORT).show()
                }
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }.start()
    }

    override fun onPause() {
        if (isSpeedBoostActive) {
            isSpeedBoostActive = false
            player?.setPlaybackSpeed(speedBeforeBoost)
            speedBoostPill.visibility = View.GONE
        }
        saveResumePosition()
        super.onPause()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip) {
            player?.pause()
        }
    }

    private fun notifyViewerClosedOnce() {
        if (closedNotified) return
        closedNotified = true
        val lastPath = items.getOrNull(currentIndex)?.relativePath ?: ""
        if (sessionId.isNotEmpty()) {
            MediaViewerSessionStore.removeSession(sessionId)
        }
        try {
            MediaViewerSessionStore.onViewerClosedListener?.invoke(lastPath, currentIndex)
        } catch (_: Exception) {
        }
    }

    override fun finish() {
        notifyViewerClosedOnce()
        super.finish()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            MediaPhotoLoader.clearMemoryCache()
        }
    }

    override fun onDestroy() {
        pendingVideoBindRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingVideoBindRunnable = null
        saveResumePosition()
        notifyViewerClosedOnce()
        detachPlayerFromHost()
        mainHandler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        MediaPhotoLoader.clearMemoryCache()
        MediaPhotoLoader.pruneDiskCacheAsync(applicationContext)
        super.onDestroy()
    }
}
