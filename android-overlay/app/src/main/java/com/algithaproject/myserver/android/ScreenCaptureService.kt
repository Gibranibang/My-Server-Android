package com.algithaproject.myserver.android

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * JNI bridge for Android Screen Stream Host mode (`Android -> PC & Web`).
 * Strict camelCase names matching exported Rust symbols in `src-tauri/src/screen_stream.rs`.
 */
object ScreenStreamHostBridge {
    @Volatile
    private var libLoaded: Boolean = false

    @Volatile
    private var loadAttempted: Boolean = false

    private fun ensureLoaded(): Boolean {
        if (libLoaded) return true
        if (loadAttempted) return false
        synchronized(this) {
            if (libLoaded) return true
            if (loadAttempted) return false
            loadAttempted = true
            try {
                System.loadLibrary("myserver_android_lib")
                libLoaded = true
            } catch (_: Throwable) {
                libLoaded = false
            }
            return libLoaded
        }
    }

    @JvmStatic
    external fun nativeStartHost(configJson: String): Boolean

    @JvmStatic
    external fun nativeStopHost()

    @JvmStatic
    external fun nativeDecideHostSession(sessionId: String, accepted: Boolean, reason: String): Boolean

    @JvmStatic
    external fun nativeSetHostPrivacyPaused(paused: Boolean)

    @JvmStatic
    external fun nativePushHostVideoFrame(data: ByteArray, isKeyframe: Boolean)

    @JvmStatic
    external fun nativePushHostAudioPacket(data: ByteArray)

    @JvmStatic
    external fun nativePollHostInputEvent(): String?

    @JvmStatic
    external fun nativeGetHostStateJson(): String

    fun startHost(configJson: String): Boolean {
        if (!ensureLoaded()) return false
        return try {
            nativeStartHost(configJson)
        } catch (_: Throwable) {
            false
        }
    }

    fun stopHost() {
        if (!ensureLoaded()) return
        try {
            nativeStopHost()
        } catch (_: Throwable) {
        }
    }

    fun decideHostSession(sessionId: String, accepted: Boolean, reason: String): Boolean {
        if (!ensureLoaded()) return false
        return try {
            nativeDecideHostSession(sessionId, accepted, reason)
        } catch (_: Throwable) {
            false
        }
    }

    fun setPrivacyPaused(paused: Boolean) {
        if (!ensureLoaded()) return
        try {
            nativeSetHostPrivacyPaused(paused)
        } catch (_: Throwable) {
        }
    }

    fun pushVideoFrame(data: ByteArray, isKeyframe: Boolean) {
        if (!ensureLoaded()) return
        try {
            nativePushHostVideoFrame(data, isKeyframe)
        } catch (_: Throwable) {
        }
    }

    fun pushAudioPacket(data: ByteArray) {
        if (!ensureLoaded()) return
        try {
            nativePushHostAudioPacket(data)
        } catch (_: Throwable) {
        }
    }

    fun pollInputEventJson(): String? {
        if (!ensureLoaded()) return null
        return try {
            nativePollHostInputEvent()
        } catch (_: Throwable) {
            null
        }
    }

    fun getHostStateJson(): String {
        if (!ensureLoaded()) return "{}"
        return try {
            nativeGetHostStateJson()
        } catch (_: Throwable) {
            "{}"
        }
    }
}

/**
 * Standard Mode Android Screen Host Foreground Service (`mediaProjection`, `targetSdk=35`).
 *
 * Features:
 * - Captures screen via `MediaProjection` + `VirtualDisplay` into hardware H.264 `MediaCodec`.
 * - Captures internal app audio via `AudioPlaybackCapture` (Android 10+) without touching
 *   audio focus so Listen Together (`MusicPlaybackService`) remains undisturbed.
 * - Auto-reconfigures encoder on rotation, foldable resize, and DeX display changes.
 * - Privacy Pause (blackout), Stop action in notification, and thermal throttling guard.
 * - Dispatches remote touch/navigation inputs via isolated `ScreenControlAccessibilityService`.
 */
class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.algithaproject.myserver.SCREEN_HOST_START"
        const val ACTION_STOP = "com.algithaproject.myserver.SCREEN_HOST_STOP"
        const val ACTION_TOGGLE_PRIVACY = "com.algithaproject.myserver.SCREEN_HOST_PRIVACY"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_CONFIG_JSON = "config_json"

        private const val CHANNEL_ID = "myserver_screen_host"
        private const val NOTIF_ID = 4920
        private const val DEFAULT_MAX_SIDE = 1280
        private const val DEFAULT_FPS = 60
        private const val DEFAULT_BITRATE_BPS = 6_000_000

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isPrivacyPaused: Boolean = false
            private set

        @Volatile
        var activeEngine: String = "standard"
            private set

        @Volatile
        var secureFlagWarning: Boolean = false
            private set

        @Volatile
        var thermalThrottled: Boolean = false
            private set

        @Volatile
        var onStateChanged: (() -> Unit)? = null
    }

    private val running = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var cachedSpsPps: ByteArray? = null

    private var encoderThread: Thread? = null
    private var audioThread: Thread? = null
    private var inputThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    private var curWidth: Int = 720
    private var curHeight: Int = 1280
    private var curDensity: Int = 320
    private var curFps: Int = DEFAULT_FPS
    private var curBitrateBps: Int = DEFAULT_BITRATE_BPS
    private var lastRotation: Int = -1
    private var dragStartX: Float = 0.5f
    private var dragStartY: Float = 0.5f
    private var pointerDown: Boolean = false
    private var curX: Float = 0.5f
    private var curY: Float = 0.5f
    private var lastMoveEmitMs: Long = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCaptureAndSelf("projection_stopped")
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (!running.get()) return
            val rot = readDisplayRotation()
            if (rot != lastRotation) {
                lastRotation = rot
                reconfigureEncoderForCurrentDisplay()
            }
        }
    }

    private var thermalListener: Any? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCaptureAndSelf("user_stop")
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PRIVACY -> {
                isPrivacyPaused = !isPrivacyPaused
                ScreenStreamHostBridge.setPrivacyPaused(isPrivacyPaused)
                if (isPrivacyPaused) {
                    pointerDown = false
                    ScreenControlAccessibilityService.releaseAllPointers()
                } else {
                    try {
                        val b = Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                        }
                        videoEncoder?.setParameters(b)
                    } catch (_: Throwable) {
                    }
                }
                try { onStateChanged?.invoke() } catch (_: Throwable) {}
                updateNotification()
                return START_STICKY
            }
            ACTION_START -> {
                val cfgRaw = intent.getStringExtra(EXTRA_CONFIG_JSON) ?: "{}"
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                startForegroundContract()
                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    stopCaptureAndSelf("missing_projection_consent")
                    return START_NOT_STICKY
                }
                startStandardCapture(resultCode, resultData, cfgRaw)
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundContract() {
        ensureChannel()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val existing = mgr.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "Remote Phone Streaming",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Active screen sharing session controls"
                    setShowBadge(false)
                }
                mgr.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val privacyIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_TOGGLE_PRIVACY
        }
        val privacyPi = PendingIntent.getService(
            this,
            11,
            privacyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            12,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusText = if (isPrivacyPaused) {
            "Privacy Pause active (screen blacked out)"
        } else if (thermalThrottled) {
            "Streaming (thermal saver active)"
        } else {
            "Sharing phone screen (Standard Mode)"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("My-Server Remote Phone")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(
                android.R.drawable.ic_lock_lock,
                if (isPrivacyPaused) "Resume" else "Privacy Pause",
                privacyPi
            )
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPi)
            .build()
    }

    private fun updateNotification() {
        try {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            mgr?.notify(NOTIF_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    private fun startStandardCapture(resultCode: Int, resultData: Intent, cfgRaw: String) {
        if (running.getAndSet(true)) return
        activeEngine = "standard"
        isRunning = true
        isPrivacyPaused = false
        secureFlagWarning = false

        val enrichedCfg = enrichHostConfig(cfgRaw)
        ScreenStreamHostBridge.startHost(enrichedCfg)

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        val projection = try {
            mpm?.getMediaProjection(resultCode, resultData)
        } catch (_: Throwable) {
            null
        }
        if (projection == null) {
            stopCaptureAndSelf("projection_init_failed")
            return
        }
        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)

        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        dm?.registerDisplayListener(displayListener, mainHandler)
        lastRotation = readDisplayRotation()
        registerThermalListener()

        reconfigureEncoderForCurrentDisplay()
        startInputDispatchThread()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startInternalAudioCapture(projection)
        }
        try { onStateChanged?.invoke() } catch (_: Throwable) {}
        updateNotification()
    }

    private fun enrichHostConfig(raw: String): String {
        return try {
            val obj = JSONObject(raw)
            val arr = JSONArray()
            for (ip in ScreenStreamNativeBridge.collectLocalIpv4Addresses()) {
                arr.put(ip)
            }
            obj.put("localIps", arr)
            obj.put("engine", "standard")
            obj.toString()
        } catch (_: Throwable) {
            raw
        }
    }

    private fun readDisplayRotation(): Int {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return 0
        @Suppress("DEPRECATION")
        return wm.defaultDisplay?.rotation ?: 0
    }

    private fun computeScaledDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val rawW: Int
        val rawH: Int
        val dpi: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val b = wm.currentWindowMetrics.bounds
            rawW = max(16, b.width())
            rawH = max(16, b.height())
            dpi = resources.configuration.densityDpi
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealMetrics(dm)
            rawW = max(16, dm.widthPixels)
            rawH = max(16, dm.heightPixels)
            dpi = max(120, dm.densityDpi)
        }
        val maxSide = max(rawW, rawH).toFloat()
        val scale = if (maxSide > DEFAULT_MAX_SIDE) DEFAULT_MAX_SIDE / maxSide else 1f
        val outW = ((rawW * scale).toInt() and 0xFFFE).coerceAtLeast(320)
        val outH = ((rawH * scale).toInt() and 0xFFFE).coerceAtLeast(320)
        return Triple(outW, outH, dpi)
    }

    @Synchronized
    private fun reconfigureEncoderForCurrentDisplay() {
        val projection = mediaProjection ?: return
        stopVideoPipelineOnly()

        val (w, h, dpi) = computeScaledDisplayMetrics()
        curWidth = w
        curHeight = h
        curDensity = dpi
        val effectiveFps = if (thermalThrottled) 30 else curFps
        val effectiveBitrate = if (thermalThrottled) 3_000_000 else curBitrateBps

        try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, effectiveBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, effectiveFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    try {
                        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    } catch (_: Throwable) {
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    } catch (_: Throwable) {
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    } catch (_: Throwable) {
                    }
                }
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()

            videoEncoder = codec
            inputSurface = surface
            virtualDisplay = projection.createVirtualDisplay(
                "MyServerRemotePhone",
                w,
                h,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                mainHandler
            )

            encoderThread = Thread({ drainVideoEncoderLoop(codec) }, "MyServer-HostVideoEnc").apply {
                isDaemon = true
                start()
            }
        } catch (_: Throwable) {
            secureFlagWarning = true
        }
    }

    private fun hasSpsOrPps(bitstream: ByteArray): Boolean {
        val n = bitstream.size
        var i = 0
        while (i + 3 < n) {
            if (bitstream[i].toInt() == 0 && bitstream[i + 1].toInt() == 0) {
                val nalOffset = when {
                    i + 4 < n && bitstream[i + 2].toInt() == 0 && bitstream[i + 3].toInt() == 1 -> i + 4
                    bitstream[i + 2].toInt() == 1 -> i + 3
                    else -> -1
                }
                if (nalOffset >= 0 && nalOffset < n) {
                    val nalType = bitstream[nalOffset].toInt() and 0x1F
                    if (nalType == 7 || nalType == 8) return true
                    i = nalOffset + 1
                    continue
                }
            }
            i++
        }
        return false
    }

    private fun drainVideoEncoderLoop(codec: MediaCodec) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Throwable) {
        }
        val info = MediaCodec.BufferInfo()
        while (running.get() && videoEncoder === codec) {
            val outIdx = try {
                codec.dequeueOutputBuffer(info, 15_000L)
            } catch (_: Throwable) {
                break
            }
            if (outIdx >= 0) {
                try {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0 && !isPrivacyPaused) {
                        val bytes = ByteArray(info.size)
                        outBuf.position(info.offset)
                        outBuf.get(bytes, 0, info.size)
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        if (isConfig) {
                            cachedSpsPps = bytes
                        } else {
                            val payload = if (isKey && cachedSpsPps != null && !hasSpsOrPps(bytes)) {
                                cachedSpsPps!! + bytes
                            } else {
                                bytes
                            }
                            ScreenStreamHostBridge.pushVideoFrame(payload, isKey)
                        }
                    }
                } finally {
                    try {
                        codec.releaseOutputBuffer(outIdx, false)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private fun startInternalAudioCapture(projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        audioThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(48_000)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()
                val minBuf = AudioRecord.getMinBufferSize(
                    48_000,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(3840)
                val recorder = AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(cfg)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(minBuf * 2)
                    .build()
                audioRecord = recorder
                recorder.startRecording()

                val pcmBuf = ByteArray(3840) // 20ms stereo 16-bit @ 48kHz
                while (running.get()) {
                    val read = recorder.read(pcmBuf, 0, pcmBuf.size)
                    if (read > 0 && !isPrivacyPaused) {
                        val slice = if (read == pcmBuf.size) pcmBuf.copyOf() else pcmBuf.copyOf(read)
                        ScreenStreamHostBridge.pushAudioPacket(slice)
                    } else if (read <= 0) {
                        SystemClock.sleep(8L)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    audioRecord?.stop()
                    audioRecord?.release()
                } catch (_: Throwable) {
                }
                audioRecord = null
            }
        }, "MyServer-HostAudioCap").apply {
            isDaemon = true
            start()
        }
    }

    private fun startInputDispatchThread() {
        inputThread = Thread({
            while (running.get()) {
                val raw = ScreenStreamHostBridge.pollInputEventJson()
                if (raw.isNullOrBlank()) {
                    SystemClock.sleep(8L)
                    continue
                }
                try {
                    val obj = JSONObject(raw)
                    if (isPrivacyPaused && obj.optString("kind") != "privacy_paused") continue
                    handleIncomingInputJson(obj)
                } catch (_: Throwable) {
                }
            }
        }, "MyServer-HostInput").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleIncomingInputJson(obj: JSONObject) {
        when (obj.optString("kind")) {
            "privacy_paused" -> {
                val nextPaused = obj.optBoolean("paused", false)
                if (isPrivacyPaused != nextPaused) {
                    isPrivacyPaused = nextPaused
                    if (isPrivacyPaused) {
                        pointerDown = false
                        ScreenControlAccessibilityService.releaseAllPointers()
                    } else {
                        try {
                            val b = Bundle().apply {
                                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                            }
                            videoEncoder?.setParameters(b)
                        } catch (_: Throwable) {
                        }
                    }
                    try { onStateChanged?.invoke() } catch (_: Throwable) {}
                    updateNotification()
                }
            }
            "move_abs" -> {
                curX = obj.optDouble("x", 0.5).toFloat().coerceIn(0f, 1f)
                curY = obj.optDouble("y", 0.5).toFloat().coerceIn(0f, 1f)
                lastMoveEmitMs = SystemClock.uptimeMillis()
                if (pointerDown) {
                    ScreenControlAccessibilityService.movePointer(curX, curY)
                }
            }
            "mouse_btn" -> {
                val pressed = obj.optBoolean("pressed", false)
                val btn = obj.optInt("button", 0)
                if (btn == 1 && !pressed) {
                    ScreenControlAccessibilityService.performNavAction(ScreenControlAccessibilityService.NAV_BACK)
                } else if (pressed) {
                    pointerDown = true
                    dragStartX = curX
                    dragStartY = curY
                    ScreenControlAccessibilityService.beginPointer(curX, curY)
                } else if (pointerDown) {
                    pointerDown = false
                    ScreenControlAccessibilityService.endPointer(curX, curY)
                }
            }
            "touch_point" -> {
                val tx = obj.optDouble("x", 0.5).toFloat().coerceIn(0f, 1f)
                val ty = obj.optDouble("y", 0.5).toFloat().coerceIn(0f, 1f)
                val tact = obj.optInt("action", 1)
                when (tact) {
                    0 -> {
                        curX = tx
                        curY = ty
                        dragStartX = tx
                        dragStartY = ty
                        pointerDown = true
                        ScreenControlAccessibilityService.beginPointer(tx, ty)
                    }
                    1 -> {
                        curX = tx
                        curY = ty
                        if (pointerDown) {
                            ScreenControlAccessibilityService.movePointer(tx, ty)
                        }
                    }
                    2 -> {
                        if (pointerDown) {
                            pointerDown = false
                            ScreenControlAccessibilityService.endPointer(tx, ty)
                        }
                    }
                    3 -> {
                        pointerDown = false
                        ScreenControlAccessibilityService.releaseAllPointers()
                    }
                }
            }
            "scroll" -> {
                val dx = obj.optInt("dx", 0)
                val dy = obj.optInt("dy", 0)
                ScreenControlAccessibilityService.dispatchScroll(dx, dy)
            }
            "key_scancode" -> {
                val sc = obj.optInt("scancode", 0)
                val ext = obj.optBoolean("extended", false)
                val pressed = obj.optBoolean("pressed", false)
                ScreenControlAccessibilityService.dispatchKeyScancode(sc, pressed, ext)
            }
            "unicode_text" -> {
                val text = obj.optString("text", "")
                if (text.isNotEmpty()) {
                    ScreenControlAccessibilityService.dispatchTextInput(text)
                }
            }
            "android_nav" -> {
                ScreenControlAccessibilityService.performNavAction(obj.optInt("action", 0))
            }
            "request_keyframe" -> {
                try {
                    val b = Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    }
                    videoEncoder?.setParameters(b)
                } catch (_: Throwable) {
                }
            }
            "release_all" -> {
                pointerDown = false
                ScreenControlAccessibilityService.releaseAllPointers()
            }
        }
    }

    private fun registerThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                val severe = status >= PowerManager.THERMAL_STATUS_SEVERE
                if (severe != thermalThrottled) {
                    thermalThrottled = severe
                    val nextBitrate = if (severe) 3_000_000 else curBitrateBps
                    try {
                        val b = Bundle().apply {
                            putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, nextBitrate)
                        }
                        videoEncoder?.setParameters(b)
                    } catch (_: Throwable) {
                    }
                    updateNotification()
                }
            }
            pm.addThermalStatusListener(mainExecutor, listener)
            thermalListener = listener
        } catch (_: Throwable) {
        }
    }

    private fun unregisterThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener ?: return
        thermalListener = null
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.removeThermalStatusListener(listener)
        } catch (_: Throwable) {
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (running.get()) {
            val rot = readDisplayRotation()
            if (rot != lastRotation) {
                lastRotation = rot
                reconfigureEncoderForCurrentDisplay()
            }
        }
    }

    private fun stopVideoPipelineOnly() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null
        try {
            videoEncoder?.stop()
        } catch (_: Throwable) {
        }
        try {
            videoEncoder?.release()
        } catch (_: Throwable) {
        }
        videoEncoder = null
        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null
        cachedSpsPps = null
    }

    private fun stopCaptureAndSelf(reason: String) {
        if (!running.getAndSet(false) && !isRunning) {
            stopSelf()
            return
        }
        isRunning = false
        isPrivacyPaused = false
        thermalThrottled = false
        ScreenControlAccessibilityService.releaseAllPointers()
        unregisterThermalListener()
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            dm?.unregisterDisplayListener(displayListener)
        } catch (_: Throwable) {
        }
        stopVideoPipelineOnly()
        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null
        ScreenStreamHostBridge.stopHost()
        try { onStateChanged?.invoke() } catch (_: Throwable) {}
        try {
            audioThread?.join(250L)
            inputThread?.join(200L)
            encoderThread?.join(200L)
        } catch (_: Throwable) {
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        if (running.get() || isRunning) {
            stopCaptureAndSelf("service_destroyed")
        }
        super.onDestroy()
    }
}
