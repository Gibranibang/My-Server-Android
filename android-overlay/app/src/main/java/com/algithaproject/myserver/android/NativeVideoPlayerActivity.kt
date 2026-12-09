package com.algithaproject.myserver.android

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Context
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
import android.text.TextUtils
import android.util.Rational
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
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
    private lateinit var playPauseBtn: TextView
    private lateinit var prevBtn: TextView
    private lateinit var nextBtn: TextView
    private lateinit var speedBtn: TextView
    private lateinit var elapsedView: TextView
    private lateinit var durationView: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var loadingSpinner: ProgressBar
    private lateinit var hudPill: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var controlsVisible = true
    private var isScrubbing = false
    private var currentSpeed = 1.0f
    private var isLandscapeLocked = false
    private var resumedOnceForTrack = false

    private val hideControlsRunnable = Runnable {
        if (player?.isPlaying == true && !isScrubbing) {
            setControlsVisible(false)
        }
    }
    private val hideHudRunnable = Runnable {
        hudPill.visibility = View.GONE
    }
    private val progressTicker = object : Runnable {
        override fun run() {
            updateProgressUi()
            mainHandler.postDelayed(this, 500L)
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

    private fun makePillButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(38)
            minWidth = dp(38)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(140, 24, 28, 22))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.argb(70, 255, 255, 255))
            }
            setOnClickListener {
                scheduleControlsAutoHide()
                onClick()
            }
        }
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
                setColor(Color.argb(190, 15, 18, 14))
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

        controlsOverlay = FrameLayout(this)

        // Top bar
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(28), dp(12), dp(12))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.argb(210, 0, 0, 0), Color.TRANSPARENT)
            )
        }
        val backBtn = makePillButton("Back") { finish() }
        topBar.addView(backBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        titleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), 0, dp(8), 0)
        }
        topBar.addView(
            titleView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        val desktopBtn = makePillButton("Desktop") { triggerContinueOnDesktop() }
        val tracksBtn = makePillButton("Tracks") { showTracksDialog() }
        speedBtn = makePillButton("1x") { showSpeedDialog() }
        val rotateBtn = makePillButton("Rotate") { toggleOrientation() }

        val btnMargin = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        }
        topBar.addView(desktopBtn, btnMargin)
        topBar.addView(tracksBtn, btnMargin)
        topBar.addView(speedBtn, btnMargin)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val pipBtn = makePillButton("PiP") { enterPipMode() }
            topBar.addView(pipBtn, btnMargin)
        }
        topBar.addView(rotateBtn, btnMargin)

        controlsOverlay.addView(
            topBar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )

        // Bottom bar
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(24))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.argb(220, 0, 0, 0), Color.TRANSPARENT)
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
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = player?.duration ?: 0L
                        if (dur > 0L) {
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
                    if (dur > 0L && sb != null) {
                        player?.seekTo(dur * sb.progress / 1000L)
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

        val transportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        prevBtn = makePillButton("Prev") {
            if (currentIndex > 0) {
                saveResumePosition()
                loadVideoAt(currentIndex - 1)
            }
        }
        val rewBtn = makePillButton("-10s") { seekByDelta(-10_000L) }
        playPauseBtn = makePillButton("Pause") {
            val p = player ?: return@makePillButton
            if (p.isPlaying) p.pause() else p.play()
            updatePlayPauseButton()
        }.apply {
            minWidth = dp(76)
            minHeight = dp(44)
        }
        val fwdBtn = makePillButton("+10s") { seekByDelta(10_000L) }
        nextBtn = makePillButton("Next") {
            if (currentIndex < playlist.size - 1) {
                saveResumePosition()
                loadVideoAt(currentIndex + 1)
            }
        }

        val tParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
            marginEnd = dp(6)
        }
        if (playlist.size > 1) transportRow.addView(prevBtn, tParams)
        transportRow.addView(rewBtn, tParams)
        transportRow.addView(playPauseBtn, tParams)
        transportRow.addView(fwdBtn, tParams)
        if (playlist.size > 1) transportRow.addView(nextBtn, tParams)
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
                setControlsVisible(!controlsVisible)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val half = rootFrame.width / 2f
                if (e.x < half) {
                    seekByDelta(-10_000L)
                } else {
                    seekByDelta(10_000L)
                }
                return true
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
            if (dur > 0L) it.coerceAtMost(dur) else it
        }
        p.seekTo(next)
        showHud(if (deltaMs < 0) "-10s" else "+10s")
        updateProgressUi()
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        controlsOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            scheduleControlsAutoHide()
        } else {
            mainHandler.removeCallbacks(hideControlsRunnable)
            enterImmersiveMode()
        }
    }

    private fun scheduleControlsAutoHide() {
        mainHandler.removeCallbacks(hideControlsRunnable)
        mainHandler.postDelayed(hideControlsRunnable, 3500L)
    }

    private fun initPlayer() {
        val headers = mutableMapOf<String, String>()
        if (authToken.isNotEmpty()) {
            headers["Authorization"] = "Bearer $authToken"
        }
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(30000)
            .setDefaultRequestProperties(headers)

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                loadingSpinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                if (state == Player.STATE_READY) {
                    maybeRestoreResumePosition()
                    updateProgressUi()
                    scheduleControlsAutoHide()
                } else if (state == Player.STATE_ENDED) {
                    clearResumePosition(playlist[currentIndex].relativePath)
                    updatePlayPauseButton()
                    setControlsVisible(true)
                }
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
        val item = playlist[currentIndex]
        titleView.text = item.name
        if (playlist.size > 1) {
            prevBtn.alpha = if (currentIndex > 0) 1f else 0.4f
            nextBtn.alpha = if (currentIndex < playlist.size - 1) 1f else 0.4f
        }
        val encodedPath = URLEncoder.encode(item.relativePath, "UTF-8")
        val streamUrl = "$backendOrigin/api/v1/storage/stream?path=$encodedPath"
        val p = player ?: return
        p.setMediaItem(MediaItem.fromUri(Uri.parse(streamUrl)))
        p.prepare()
        p.setPlaybackSpeed(currentSpeed)
        p.playWhenReady = true
        setControlsVisible(true)
    }

    private fun updatePlayPauseButton() {
        val playing = player?.isPlaying == true
        playPauseBtn.text = if (playing) "Pause" else "Play"
    }

    private fun updateProgressUi() {
        val p = player ?: return
        val dur = p.duration
        val pos = p.currentPosition
        if (dur > 0L && dur != C.TIME_UNSET) {
            durationView.text = formatMs(dur)
            if (!isScrubbing) {
                elapsedView.text = formatMs(pos)
                seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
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
                speedBtn.text = if (currentSpeed == 1.0f) "1x" else "${currentSpeed}x"
                dlg.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTracksDialog() {
        val p = player ?: return
        val groups = p.currentTracks.groups
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        labels.add("Subtitles: Off")
        actions.add {
            p.trackSelectionParameters = p.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }

        var audioIdx = 1
        var subIdx = 1
        for (g in groups) {
            if (g.type == C.TRACK_TYPE_AUDIO) {
                for (i in 0 until g.length) {
                    val fmt = g.getTrackFormat(i)
                    val lang = fmt.language ?: "Audio $audioIdx"
                    val lbl = fmt.label ?: lang
                    val selMark = if (g.isTrackSelected(i)) " [Active]" else ""
                    labels.add("Audio: $lbl$selMark")
                    val groupRef = g
                    val trackIdx = i
                    actions.add {
                        p.trackSelectionParameters = p.trackSelectionParameters
                            .buildUpon()
                            .setOverrideForType(TrackSelectionOverride(groupRef.mediaTrackGroup, trackIdx))
                            .build()
                    }
                    audioIdx++
                }
            } else if (g.type == C.TRACK_TYPE_TEXT) {
                for (i in 0 until g.length) {
                    val fmt = g.getTrackFormat(i)
                    val lang = fmt.language ?: "Subtitle $subIdx"
                    val lbl = fmt.label ?: lang
                    val selMark = if (g.isTrackSelected(i)) " [Active]" else ""
                    labels.add("Subtitle: $lbl$selMark")
                    val groupRef = g
                    val trackIdx = i
                    actions.add {
                        p.trackSelectionParameters = p.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(TrackSelectionOverride(groupRef.mediaTrackGroup, trackIdx))
                            .build()
                    }
                    subIdx++
                }
            }
        }

        if (labels.size <= 1) {
            Toast.makeText(applicationContext, "No alternate audio or subtitle tracks", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Audio & Subtitles")
            .setItems(labels.toTypedArray()) { dlg, which ->
                actions[which].invoke()
                dlg.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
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
                val arr = JSONObject(body).optJSONArray("targets") ?: JSONArray()
                val targets = mutableListOf<DesktopTargetEntry>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("device_id", "").trim()
                    val nm = o.optString("device_name", id).trim().ifEmpty { id }
                    val owner = o.optString("owner_username", "").trim()
                    val isOwn = o.optBoolean("is_own_account", true)
                    if (id.isNotEmpty()) {
                        targets.add(DesktopTargetEntry(id, nm, owner, isOwn))
                    }
                }
                runOnUiThread {
                    when {
                        targets.isEmpty() -> {
                            Toast.makeText(applicationContext, "No Desktop connected", Toast.LENGTH_SHORT).show()
                        }
                        targets.size == 1 && targets[0].isOwnAccount -> {
                            dispatchDesktopContinue(item.relativePath, targets[0].deviceId, targets[0].deviceName, startSec, "")
                        }
                        else -> {
                            val labels = targets.map { t ->
                                if (t.isOwnAccount || t.ownerUsername.isEmpty()) {
                                    t.deviceName
                                } else {
                                    "${t.deviceName} (@${t.ownerUsername} - Approval)"
                                }
                            }.toTypedArray()
                            AlertDialog.Builder(this)
                                .setTitle("Choose Target Desktop")
                                .setItems(labels) { dlg, which ->
                                    dlg.dismiss()
                                    val chosen = targets[which]
                                    if (chosen.isOwnAccount) {
                                        dispatchDesktopContinue(
                                            item.relativePath,
                                            chosen.deviceId,
                                            chosen.deviceName,
                                            startSec,
                                            ""
                                        )
                                    } else {
                                        AlertDialog.Builder(this)
                                            .setTitle("Confirm Send to Other User")
                                            .setMessage("Send video to ${chosen.deviceName} (@${chosen.ownerUsername})? The recipient must approve within 60 seconds.")
                                            .setPositiveButton("Send Request") { cdlg, _ ->
                                                cdlg.dismiss()
                                                dispatchDesktopContinue(
                                                    item.relativePath,
                                                    chosen.deviceId,
                                                    chosen.deviceName,
                                                    startSec,
                                                    chosen.ownerUsername
                                                )
                                            }
                                            .setNegativeButton("Cancel", null)
                                            .show()
                                    }
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                        }
                    }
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
