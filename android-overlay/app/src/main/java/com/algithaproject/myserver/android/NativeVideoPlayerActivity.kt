package com.algithaproject.myserver.android

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.TextUtils
import android.util.Rational
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

@OptIn(UnstableApi::class)
class NativeVideoPlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_BACKEND_ORIGIN = "backend_origin"
        const val EXTRA_AUTH_TOKEN = "auth_token"
        const val EXTRA_PLAYLIST_JSON = "playlist_json"
        const val EXTRA_START_INDEX = "start_index"
        private const val RESUME_PREFS = "myserver_video_resume"
        private val SUBTITLE_EXTS = setOf(".srt", ".vtt", ".ass", ".ssa", ".ttml", ".dfxp", ".tx3g")
    }

    private data class VideoEntry(val name: String, val relativePath: String)

    private var backendOrigin: String = ""
    private var authToken: String = ""
    private val playlist = mutableListOf<VideoEntry>()
    private var currentIndex: Int = 0
    private var player: ExoPlayer? = null

    private lateinit var rootFrame: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var controlsOverlay: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var moreBtn: ImageButton
    private lateinit var moreMenuScroll: ScrollView
    private lateinit var moreMenuPill: LinearLayout
    private lateinit var subtitleMenuLabel: TextView
    private lateinit var audioMenuLabel: TextView
    private lateinit var speedMenuLabel: TextView
    private lateinit var playPauseBtn: ImageButton
    private lateinit var prevBtn: ImageButton
    private lateinit var nextBtn: ImageButton
    private lateinit var rotateBtn: ImageButton
    private lateinit var elapsedView: TextView
    private lateinit var durationView: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var loadingSpinner: ProgressBar
    private lateinit var hudPill: TextView
    private lateinit var speedBoostPill: TextView
    private lateinit var seekHudLayout: LinearLayout
    private lateinit var seekHudIcon: ImageView
    private lateinit var seekHudText: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var controlsVisible = true
    private var moreMenuVisible = false
    private var isScrubbing = false
    private var currentSpeed = 1.0f
    private var isSpeedBoostActive = false
    private var speedBeforeBoost = 1.0f
    private var isLandscapeLocked = false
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
        if (player?.isPlaying == true && !isScrubbing && !moreMenuVisible) {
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

        backendOrigin = (intent.getStringExtra(EXTRA_BACKEND_ORIGIN) ?: "").trim().trimEnd('/')
        authToken = (intent.getStringExtra(EXTRA_AUTH_TOKEN) ?: "").trim()
        val rawPlaylist = intent.getStringExtra(EXTRA_PLAYLIST_JSON) ?: "[]"
        try {
            val arr = JSONArray(rawPlaylist)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rel = obj.optString("relative_path", "").trim()
                val name = obj.optString("name", "").trim().ifEmpty { rel.substringAfterLast('/') }
                if (rel.isNotEmpty()) {
                    playlist.add(VideoEntry(name = name, relativePath = rel))
                }
            }
        } catch (_: Exception) {
        }
        if (playlist.isEmpty() || backendOrigin.isEmpty()) {
            finish()
            return
        }
        currentIndex = intent.getIntExtra(EXTRA_START_INDEX, 0).coerceIn(0, playlist.size - 1)

        buildUi()
        enterImmersiveMode()
        initPlayer()
        loadVideoAt(currentIndex)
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
        sizeDp: Int = 42,
        padDp: Int = 9,
        bgColor: Int = Color.argb(145, 24, 28, 22),
        strokeColor: Int = Color.argb(65, 255, 255, 255),
        onClick: () -> Unit
    ): ImageButton {
        return ImageButton(this).apply {
            setImageResource(resId)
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
            setBackgroundColor(Color.BLACK)
        }

        playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            keepScreenOn = true
            setBackgroundColor(Color.BLACK)
        }
        playerView.subtitleView?.apply {
            setApplyEmbeddedStyles(true)
            setApplyEmbeddedFontSizes(false)
            setFractionalTextSize(0.056f)
            setBottomPaddingFraction(0.10f)
            setStyle(
                CaptionStyleCompat(
                    Color.WHITE,
                    Color.argb(175, 0, 0, 0),
                    Color.TRANSPARENT,
                    CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                    Color.BLACK,
                    Typeface.DEFAULT_BOLD
                )
            )
        }
        rootFrame.addView(
            playerView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        setupGestureOverlay()

        loadingSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.VISIBLE
        }
        rootFrame.addView(
            loadingSpinner,
            FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER)
        )

        hudPill = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.argb(195, 15, 18, 14))
                cornerRadius = dp(18).toFloat()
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
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.argb(215, 20, 26, 18))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#84CC16"))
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
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.argb(195, 15, 18, 14))
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.argb(70, 255, 255, 255))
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
            setPadding(dp(12), dp(28), dp(12), dp(12))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(215, 0, 0, 0), Color.TRANSPARENT)
            )
        }
        val backBtn = makeIconButton(R.drawable.ic_vp_back, "Back", sizeDp = 42, padDp = 9) { finish() }
        topBar.addView(backBtn)

        titleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), 0, dp(12), 0)
        }
        topBar.addView(
            titleView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        moreBtn = makeIconButton(R.drawable.ic_vp_more, "More Options", sizeDp = 42, padDp = 9) {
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
                setColor(Color.argb(238, 18, 22, 16))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.argb(65, 255, 255, 255))
            }
        }

        val (subRow, subLbl) = makeMenuRow(R.drawable.ic_vp_tracks, "Subtitles: Auto") {
            showSubtitleDialog()
        }
        subtitleMenuLabel = subLbl
        moreMenuPill.addView(subRow)

        val (addSubRow, _) = makeMenuRow(R.drawable.ic_vp_subtitle_add, "Add Subtitle File") {
            showAddSubtitleSourceDialog()
        }
        moreMenuPill.addView(addSubRow)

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
            setPadding(dp(14), dp(12), dp(14), dp(24))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.argb(225, 0, 0, 0), Color.TRANSPARENT)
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
            typeface = Typeface.MONOSPACE
        }
        durationView = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.argb(200, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
        }
        seekBar = SeekBar(this).apply {
            max = 1000
            minimumHeight = dp(32)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = player?.duration ?: 0L
                        if (dur > 0L && dur != C.TIME_UNSET) {
                            elapsedView.text = formatMs(dur * progress / 1000L)
                        }
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isScrubbing = true
                    mainHandler.removeCallbacks(hideControlsRunnable)
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isScrubbing = false
                    val dur = player?.duration ?: 0L
                    if (dur > 0L && dur != C.TIME_UNSET && sb != null) {
                        val targetMs = dur * sb.progress / 1000L
                        seekTargetMs = targetMs
                        seekGuardUntilMs = System.currentTimeMillis() + 1400L
                        elapsedView.text = formatMs(targetMs)
                        player?.seekTo(targetMs)
                    }
                    scheduleControlsAutoHide()
                }
            })
        }
        timeRow.addView(elapsedView)
        timeRow.addView(seekBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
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
        prevBtn = makeIconButton(R.drawable.ic_vp_prev, "Previous Video", sizeDp = 46, padDp = 11) {
            if (currentIndex > 0) {
                saveResumePosition()
                loadVideoAt(currentIndex - 1)
            } else {
                Toast.makeText(applicationContext, "First video in folder", Toast.LENGTH_SHORT).show()
            }
        }
        playPauseBtn = makeIconButton(
            R.drawable.ic_vp_pause,
            "Play or Pause",
            sizeDp = 56,
            padDp = 14,
            bgColor = Color.parseColor("#65A30D"),
            strokeColor = Color.argb(90, 255, 255, 255)
        ) {
            val p = player ?: return@makeIconButton
            if (p.isPlaying) p.pause() else p.play()
            updatePlayPauseButton()
        }
        nextBtn = makeIconButton(R.drawable.ic_vp_next, "Next Video", sizeDp = 46, padDp = 11) {
            if (currentIndex < playlist.size - 1) {
                saveResumePosition()
                loadVideoAt(currentIndex + 1)
            } else {
                Toast.makeText(applicationContext, "Last video in folder", Toast.LENGTH_SHORT).show()
            }
        }
        rotateBtn = makeIconButton(R.drawable.ic_vp_rotate, "Rotate Screen", sizeDp = 42, padDp = 9) {
            toggleOrientation()
        }

        val sideParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
        }
        val playParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply {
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

        rootFrame.addView(
            controlsOverlay,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        setContentView(rootFrame)
    }

    private fun setMoreMenuVisible(visible: Boolean) {
        moreMenuVisible = visible
        moreMenuScroll.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            mainHandler.removeCallbacks(hideControlsRunnable)
            updateTrackStatusLabels()
        } else {
            scheduleControlsAutoHide()
        }
    }

    private fun setupGestureOverlay() {
        val gestureView = View(this)
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        var downX = 0f
        var downY = 0f
        var draggingVertical = false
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
                    try {
                        rootFrame.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    } catch (_: Exception) {
                    }
                }
            }
        })

        gestureView.setOnTouchListener { _, ev ->
            detector.onTouchEvent(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    draggingVertical = false
                    val lp = window.attributes
                    startBrightness = if (lp.screenBrightness in 0f..1f) lp.screenBrightness else 0.5f
                    startVolume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
                    maxVolume = (audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isSpeedBoostActive) return@setOnTouchListener true
                    val dy = downY - ev.y
                    val dx = ev.x - downX
                    if (!draggingVertical && abs(dy) > dp(24) && abs(dy) > abs(dx) * 1.4f) {
                        draggingVertical = true
                    }
                    if (draggingVertical && rootFrame.height > 0) {
                        val deltaRatio = dy / (rootFrame.height * 0.65f)
                        if (downX < rootFrame.width / 2f) {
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
                    draggingVertical = false
                    if (isSpeedBoostActive) {
                        isSpeedBoostActive = false
                        player?.setPlaybackSpeed(speedBeforeBoost)
                        speedBoostPill.visibility = View.GONE
                    }
                }
            }
            true
        }
        rootFrame.addView(
            gestureView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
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
            mainHandler.removeCallbacks(hideControlsRunnable)
            enterImmersiveMode()
        } else {
            updateTrackStatusLabels()
            scheduleControlsAutoHide()
        }
    }

    private fun scheduleControlsAutoHide() {
        mainHandler.removeCallbacks(hideControlsRunnable)
        if (!moreMenuVisible) {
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

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory))
            .build()

        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .setSelectUndeterminedTextLanguage(true)
            .setIgnoredTextSelectionFlags(0)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                loadingSpinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                if (state == Player.STATE_READY) {
                    if (seekTargetMs >= 0L && abs(exo.currentPosition - seekTargetMs) < 3000L) {
                        seekGuardUntilMs = 0L
                        seekTargetMs = -1L
                    }
                    maybeRestoreResumePosition()
                    updateProgressUi()
                    updateTrackStatusLabels()
                    scheduleControlsAutoHide()
                } else if (state == Player.STATE_ENDED) {
                    clearResumePosition(playlist[currentIndex].relativePath)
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
                        exo.trackSelectionParameters = exo.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setSelectUndeterminedTextLanguage(true)
                            .setIgnoredTextSelectionFlags(0)
                            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                            .addOverride(TrackSelectionOverride(lastTextGroup.mediaTrackGroup, 0))
                            .build()
                    }
                }
                updateTrackStatusLabels()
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
        currentIndex = index.coerceIn(0, playlist.size - 1)
        resumedOnceForTrack = false
        seekGuardUntilMs = 0L
        seekTargetMs = -1L
        externalSubtitles.clear()
        pendingSelectExternalSubtitle = false
        subtitlePrefEnabled = true

        val item = playlist[currentIndex]
        titleView.text = item.name
        prevBtn.alpha = if (currentIndex > 0) 1f else 0.38f
        nextBtn.alpha = if (currentIndex < playlist.size - 1) 1f else 0.38f

        val encodedPath = URLEncoder.encode(item.relativePath, "UTF-8")
        currentStreamUrl = "$backendOrigin/api/v1/storage/stream?path=$encodedPath&full_range=1"
        val p = player ?: return
        p.trackSelectionParameters = p.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setSelectUndeterminedTextLanguage(true)
            .setIgnoredTextSelectionFlags(0)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
        p.setMediaItem(MediaItem.fromUri(Uri.parse(currentStreamUrl)))
        p.prepare()
        p.setPlaybackSpeed(currentSpeed)
        p.playWhenReady = true
        updateTrackStatusLabels()
        setControlsVisible(true)
    }

    private fun attachExternalSubtitle(uri: Uri, label: String, mimeType: String) {
        val p = player ?: return
        val resumePos = p.currentPosition.coerceAtLeast(0L)
        val wasPlaying = p.playWhenReady
        resumedOnceForTrack = true
        subtitlePrefEnabled = true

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
        Toast.makeText(applicationContext, "Added subtitle: $label", Toast.LENGTH_SHORT).show()
        updateTrackStatusLabels()
    }

    private fun updatePlayPauseButton() {
        val playing = player?.isPlaying == true
        playPauseBtn.setImageResource(if (playing) R.drawable.ic_vp_pause else R.drawable.ic_vp_play)
        playPauseBtn.contentDescription = if (playing) "Pause" else "Play"
    }

    private fun updateProgressUi() {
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
                        val fmt = g.getTrackFormat(i)
                        val lbl = (fmt.label ?: fmt.language ?: "Track $sIdx").trim()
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

        if (::subtitleMenuLabel.isInitialized) {
            subtitleMenuLabel.text = when {
                !subtitlePrefEnabled || p?.trackSelectionParameters?.disabledTrackTypes?.contains(C.TRACK_TYPE_TEXT) == true ->
                    "Subtitles: Off"
                activeSubName != null -> "Subtitles: $activeSubName"
                subCount > 0 -> "Subtitles: Ready ($subCount)"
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

    private fun saveResumePosition() {
        val p = player ?: return
        val dur = p.duration
        val pos = p.currentPosition
        val rel = playlist.getOrNull(currentIndex)?.relativePath ?: return
        if (dur <= 120_000L || dur == C.TIME_UNSET) return
        val prefs = getSharedPreferences(RESUME_PREFS, MODE_PRIVATE)
        if (pos in 5_000L..(dur * 95L / 100L)) {
            prefs.edit().putLong(rel, pos).apply()
        } else {
            prefs.edit().remove(rel).apply()
        }
    }

    private fun clearResumePosition(relPath: String) {
        getSharedPreferences(RESUME_PREFS, MODE_PRIVATE).edit().remove(relPath).apply()
    }

    private fun maybeRestoreResumePosition() {
        if (resumedOnceForTrack) return
        resumedOnceForTrack = true
        val p = player ?: return
        val dur = p.duration
        val rel = playlist.getOrNull(currentIndex)?.relativePath ?: return
        if (dur <= 120_000L || dur == C.TIME_UNSET) return
        val saved = getSharedPreferences(RESUME_PREFS, MODE_PRIVATE).getLong(rel, 0L)
        if (saved in 5_000L..(dur * 95L / 100L)) {
            seekTargetMs = saved
            seekGuardUntilMs = System.currentTimeMillis() + 1400L
            p.seekTo(saved)
            Toast.makeText(applicationContext, "Resumed at ${formatMs(saved)}", Toast.LENGTH_SHORT).show()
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

    private fun showSubtitleDialog() {
        val p = player ?: return
        val groups = p.currentTracks.groups
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        var checkedIdx = 0

        val isTextDisabled =
            !subtitlePrefEnabled || p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)

        labels.add("Turn Off Subtitles")
        actions.add {
            subtitlePrefEnabled = false
            p.trackSelectionParameters = p.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            updateTrackStatusLabels()
            Toast.makeText(applicationContext, "Subtitles turned off", Toast.LENGTH_SHORT).show()
        }

        var subIdx = 1
        var anySelected = false
        for (g in groups) {
            if (g.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until g.length) {
                val fmt = g.getTrackFormat(i)
                val lang = fmt.language ?: "und"
                val baseLbl = fmt.label ?: if (lang != "und") lang else "Subtitle $subIdx"
                val supported = g.isTrackSupported(i)
                val selected = !isTextDisabled && g.isTrackSelected(i)
                if (selected) {
                    checkedIdx = labels.size
                    anySelected = true
                }
                val suffix = when {
                    !supported -> " (Unsupported bitmap/codec)"
                    else -> ""
                }
                labels.add("$baseLbl$suffix")
                val groupRef = g
                val trackIdx = i
                actions.add {
                    if (!supported) {
                        Toast.makeText(
                            applicationContext,
                            "Subtitle format is not supported natively; add an .srt, .vtt, or .ass file instead.",
                            Toast.LENGTH_LONG
                        ).show()
                        return@add
                    }
                    subtitlePrefEnabled = true
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setSelectUndeterminedTextLanguage(true)
                        .setIgnoredTextSelectionFlags(0)
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .addOverride(TrackSelectionOverride(groupRef.mediaTrackGroup, trackIdx))
                        .build()
                    subtitleMenuLabel.text = "Subtitles: $baseLbl"
                    Toast.makeText(applicationContext, "Subtitle ON: $baseLbl", Toast.LENGTH_SHORT).show()
                }
                subIdx++
            }
        }
        if (isTextDisabled || !anySelected) {
            checkedIdx = 0
        }

        labels.add("+ Add Subtitle File (.srt / .vtt / .ass)...")
        actions.add {
            showAddSubtitleSourceDialog()
        }

        AlertDialog.Builder(this)
            .setTitle("Subtitles")
            .setSingleChoiceItems(labels.toTypedArray(), checkedIdx) { dlg, which ->
                actions[which].invoke()
                dlg.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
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

    private fun showAddSubtitleSourceDialog() {
        val options = arrayOf(
            "Pick from Device Storage (.srt, .vtt, .ass)",
            "Pick from Server Folder"
        )
        AlertDialog.Builder(this)
            .setTitle("Add Subtitle File")
            .setItems(options) { dlg, which ->
                dlg.dismiss()
                if (which == 0) {
                    subtitlePickerLauncher.launch(arrayOf("*/*"))
                } else {
                    showServerFolderSubtitlesDialog()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showServerFolderSubtitlesDialog() {
        val item = playlist.getOrNull(currentIndex) ?: return
        val parentDir = if (item.relativePath.contains('/')) {
            item.relativePath.substringBeforeLast('/')
        } else {
            ""
        }
        Toast.makeText(applicationContext, "Scanning folder for subtitles...", Toast.LENGTH_SHORT).show()
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val encDir = URLEncoder.encode(parentDir, "UTF-8")
                conn = (URL("$backendOrigin/api/v1/storage/browse-files?path=$encDir").openConnection() as HttpURLConnection).apply {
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
                val items = rootObj.optJSONArray("items") ?: JSONArray()
                val subList = mutableListOf<VideoEntry>()
                for (i in 0 until items.length()) {
                    val o = items.optJSONObject(i) ?: continue
                    if (o.optBoolean("is_dir", false)) continue
                    val name = o.optString("name", "").trim()
                    val rel = o.optString("relative_path", "").trim()
                    val ext = o.optString("extension", "").lowercase().ifEmpty {
                        if (name.contains('.')) ".${name.substringAfterLast('.').lowercase()}" else ""
                    }
                    if (rel.isNotEmpty() && ext in SUBTITLE_EXTS) {
                        subList.add(VideoEntry(name = name, relativePath = rel))
                    }
                }
                runOnUiThread {
                    if (subList.isEmpty()) {
                        Toast.makeText(
                            applicationContext,
                            "No subtitle files (.srt/.vtt/.ass) found in this folder",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@runOnUiThread
                    }
                    val names = subList.map { it.name }.toTypedArray()
                    AlertDialog.Builder(this)
                        .setTitle("Server Subtitles")
                        .setItems(names) { dlg, which ->
                            dlg.dismiss()
                            val chosen = subList[which]
                            val mime = guessSubtitleMimeType(chosen.name) ?: MimeTypes.APPLICATION_SUBRIP
                            val encSub = URLEncoder.encode(chosen.relativePath, "UTF-8")
                            val subUrl = "$backendOrigin/api/v1/storage/stream?path=$encSub&full_range=1"
                            attachExternalSubtitle(Uri.parse(subUrl), chosen.name, mime)
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } catch (_: Exception) {
                runOnUiThread {
                    Toast.makeText(applicationContext, "Could not load folder subtitles", Toast.LENGTH_SHORT).show()
                }
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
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
            controlsOverlay.visibility = View.GONE
            hudPill.visibility = View.GONE
            seekHudLayout.visibility = View.GONE
            speedBoostPill.visibility = View.GONE
        } else {
            setControlsVisible(true)
        }
    }

    private data class DesktopTargetEntry(
        val deviceId: String,
        val deviceName: String,
        val ownerUsername: String,
        val isOwnAccount: Boolean
    )

    private fun triggerContinueOnDesktop() {
        val item = playlist.getOrNull(currentIndex) ?: return
        val startSec = ((player?.currentPosition ?: 0L) / 1000L).coerceAtLeast(0L)
        player?.pause()
        updatePlayPauseButton()
        saveResumePosition()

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
                    val labels = mutableListOf<String>()
                    val actions = mutableListOf<() -> Unit>()
                    for (d in ownDevices) {
                        labels.add("My Device: ${d.deviceName}")
                        actions.add {
                            dispatchDesktopContinue(item.relativePath, d.deviceId, d.deviceName, startSec, "")
                        }
                    }
                    for ((owner, devs) in otherByOwner) {
                        val label = if (devs.size == 1) {
                            "Other User: @$owner (${devs[0].deviceName})"
                        } else {
                            "Other User: @$owner (${devs.size} devices)"
                        }
                        labels.add(label)
                        actions.add {
                            if (devs.size == 1) {
                                confirmCrossDesktopSend(item.relativePath, devs[0], startSec)
                            } else {
                                val devLabels = devs.map { it.deviceName }.toTypedArray()
                                AlertDialog.Builder(this)
                                    .setTitle("@$owner Devices")
                                    .setItems(devLabels) { subDlg, whichDev ->
                                        subDlg.dismiss()
                                        confirmCrossDesktopSend(item.relativePath, devs[whichDev], startSec)
                                    }
                                    .setNegativeButton("Cancel", null)
                                    .show()
                            }
                        }
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Open on Desktop")
                        .setItems(labels.toTypedArray()) { dlg, which ->
                            dlg.dismiss()
                            actions[which].invoke()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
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

    private fun confirmCrossDesktopSend(relPath: String, target: DesktopTargetEntry, startSec: Long) {
        AlertDialog.Builder(this)
            .setTitle("Confirm Send to Other Account")
            .setMessage("Send video to ${target.deviceName} (@${target.ownerUsername})? The recipient has 60 seconds to approve.")
            .setPositiveButton("Send Request") { dlg, _ ->
                dlg.dismiss()
                dispatchDesktopContinue(relPath, target.deviceId, target.deviceName, startSec, target.ownerUsername)
            }
            .setNegativeButton("Cancel", null)
            .show()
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

    override fun onDestroy() {
        saveResumePosition()
        mainHandler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }
}
