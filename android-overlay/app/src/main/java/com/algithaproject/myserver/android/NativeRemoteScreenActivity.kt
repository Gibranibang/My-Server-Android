package com.algithaproject.myserver.android

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.PathParser
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * JNI bridge to the 100% Rust `str0m` 0.14 WebRTC client core in `src-tauri/src/screen_stream.rs`.
 * Every `@JvmStatic external fun` name is strictly camelCase (zero underscores) to match the
 * exported `Java_com_algithaproject_myserver_android_ScreenStreamNativeBridge_<name>` symbols.
 */
object ScreenStreamNativeBridge {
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
            } catch (_: UnsatisfiedLinkError) {
                libLoaded = false
            } catch (_: Throwable) {
                libLoaded = false
            }
            return libLoaded
        }
    }

    @JvmStatic
    external fun nativeStartClient(configJson: String): Boolean

    @JvmStatic
    external fun nativeStopClient()

    @JvmStatic
    external fun nativeNotifyNetworkChanged(localIpsJson: String): Boolean

    @JvmStatic
    external fun nativeSendInputPacket(packet: ByteArray): Boolean

    @JvmStatic
    external fun nativeReleaseAllInputs()

    @JvmStatic
    external fun nativeSelectMonitor(monitorId: String): Boolean

    @JvmStatic
    external fun nativeRequestKeyframe()

    @JvmStatic
    external fun nativePollVideoFrame(): ByteArray?

    @JvmStatic
    external fun nativePollAudioPacket(): ByteArray?

    @JvmStatic
    external fun nativeGetStateJson(): String

    fun startClient(configJson: String): Boolean {
        if (!ensureLoaded()) return false
        return try {
            nativeStartClient(configJson)
        } catch (_: Throwable) {
            false
        }
    }

    fun stopClient() {
        if (!ensureLoaded()) return
        try {
            nativeStopClient()
        } catch (_: Throwable) {
        }
    }

    fun notifyNetworkChanged(localIpsJson: String): Boolean {
        if (!ensureLoaded()) return false
        return try {
            nativeNotifyNetworkChanged(localIpsJson)
        } catch (_: Throwable) {
            false
        }
    }

    fun sendInputPacket(packet: ByteArray): Boolean {
        if (!ensureLoaded()) return false
        return try {
            nativeSendInputPacket(packet)
        } catch (_: Throwable) {
            false
        }
    }

    fun releaseAllInputs() {
        if (!ensureLoaded()) return
        try {
            nativeReleaseAllInputs()
        } catch (_: Throwable) {
        }
    }

    fun selectMonitor(monitorId: String): Boolean {
        if (!ensureLoaded()) return false
        return try {
            nativeSelectMonitor(monitorId)
        } catch (_: Throwable) {
            false
        }
    }

    fun requestKeyframe() {
        if (!ensureLoaded()) return
        try {
            nativeRequestKeyframe()
        } catch (_: Throwable) {
        }
    }

    fun pollVideoFrame(): ByteArray? {
        if (!ensureLoaded()) return null
        return try {
            nativePollVideoFrame()
        } catch (_: Throwable) {
            null
        }
    }

    fun pollAudioPacket(): ByteArray? {
        if (!ensureLoaded()) return null
        return try {
            nativePollAudioPacket()
        } catch (_: Throwable) {
            null
        }
    }

    fun getStateJson(): String {
        if (!ensureLoaded()) return "{}"
        return try {
            nativeGetStateJson()
        } catch (_: Throwable) {
            "{}"
        }
    }

    /**
     * Collects active non-loopback, non-link-local IPv4 addresses across LAN Wi-Fi,
     * Cellular, and ZeroTier `tun*` interfaces for ICE host candidates.
     */
    fun collectLocalIpv4Addresses(): List<String> {
        val out = LinkedHashSet<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress && !addr.isAnyLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        if (host.isNotBlank()) out.add(host)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return out.toList()
    }

    fun collectLocalIpv4AddressesJson(): String {
        val arr = JSONArray()
        for (ip in collectLocalIpv4Addresses()) {
            arr.put(ip)
        }
        return arr.toString()
    }
}

/**
 * Byte-identical binary v1 encoder matching `myserver-stream-proto/src/input.rs`.
 * Header: `[1B version=1][1B kind][4B seq BE]`.
 */
object ScreenInputPacketEncoder {
    private const val VERSION: Byte = 1
    private const val KIND_MOVE_REL: Byte = 0x01
    private const val KIND_MOVE_ABS: Byte = 0x02
    private const val KIND_MOUSE_BTN: Byte = 0x03
    private const val KIND_SCROLL: Byte = 0x04
    private const val KIND_KEY_SCANCODE: Byte = 0x05
    private const val KIND_UNICODE_TEXT: Byte = 0x06
    private const val KIND_TOUCH_POINT: Byte = 0x07
    private const val KIND_HEARTBEAT: Byte = 0x0A
    private const val KIND_RELEASE_ALL: Byte = 0x0B

    const val TOUCH_ACTION_DOWN: Int = 0
    const val TOUCH_ACTION_MOVE: Int = 1
    const val TOUCH_ACTION_UP: Int = 2
    const val TOUCH_ACTION_CANCEL: Int = 3

    private const val MAX_REL_DELTA = 2000
    private const val MAX_SCROLL_DELTA = 1200
    private const val MAX_UNICODE_BYTES = 120

    private val seqCounter = AtomicInteger(1)

    private fun nextSeq(): Int {
        val cur = seqCounter.getAndIncrement()
        return if (cur == 0) seqCounter.getAndIncrement() else cur
    }

    private fun header(kind: Byte, payloadLen: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(6 + payloadLen).order(ByteOrder.BIG_ENDIAN)
        buf.put(VERSION)
        buf.put(kind)
        buf.putInt(nextSeq())
        return buf
    }

    fun moveRel(dx: Int, dy: Int): ByteArray {
        val cx = dx.coerceIn(-MAX_REL_DELTA, MAX_REL_DELTA).toShort()
        val cy = dy.coerceIn(-MAX_REL_DELTA, MAX_REL_DELTA).toShort()
        val buf = header(KIND_MOVE_REL, 4)
        buf.putShort(cx)
        buf.putShort(cy)
        return buf.array()
    }

    fun moveAbs(xNorm: Float, yNorm: Float): ByteArray {
        val x = if (xNorm.isNaN()) 0 else (xNorm.coerceIn(0f, 1f) * 65535f).roundToInt()
        val y = if (yNorm.isNaN()) 0 else (yNorm.coerceIn(0f, 1f) * 65535f).roundToInt()
        val buf = header(KIND_MOVE_ABS, 4)
        buf.putShort(x.toShort())
        buf.putShort(y.toShort())
        return buf.array()
    }

    fun mouseBtn(button: Int, pressed: Boolean): ByteArray {
        val buf = header(KIND_MOUSE_BTN, 2)
        buf.put((button.coerceIn(0, 4)).toByte())
        buf.put(if (pressed) 1.toByte() else 0.toByte())
        return buf.array()
    }

    fun scroll(dx: Int, dy: Int): ByteArray {
        val cx = dx.coerceIn(-MAX_SCROLL_DELTA, MAX_SCROLL_DELTA).toShort()
        val cy = dy.coerceIn(-MAX_SCROLL_DELTA, MAX_SCROLL_DELTA).toShort()
        val buf = header(KIND_SCROLL, 4)
        buf.putShort(cx)
        buf.putShort(cy)
        return buf.array()
    }

    fun keyScancode(scancode: Int, pressed: Boolean, extended: Boolean): ByteArray {
        var flags = 0
        if (pressed) flags = flags or 0x01
        if (extended) flags = flags or 0x02
        val buf = header(KIND_KEY_SCANCODE, 3)
        buf.putShort(scancode.toShort())
        buf.put(flags.toByte())
        return buf.array()
    }

    fun unicodeText(raw: String): ByteArray {
        val sb = StringBuilder()
        var byteLen = 0
        for (ch in raw) {
            val code = ch.code
            if (code < 0x20 || code == 0x7F) continue
            val chunk = ch.toString().toByteArray(Charsets.UTF_8)
            if (byteLen + chunk.size > MAX_UNICODE_BYTES) break
            sb.append(ch)
            byteLen += chunk.size
        }
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        val buf = header(KIND_UNICODE_TEXT, 1 + bytes.size)
        buf.put(bytes.size.toByte())
        buf.put(bytes)
        return buf.array()
    }

    fun touchPoint(
        pointerId: Int,
        action: Int,
        xNorm: Float,
        yNorm: Float,
        pressure: Float
    ): ByteArray {
        val x = if (xNorm.isNaN()) 0 else (xNorm.coerceIn(0f, 1f) * 65535f).roundToInt()
        val y = if (yNorm.isNaN()) 0 else (yNorm.coerceIn(0f, 1f) * 65535f).roundToInt()
        val p = if (pressure.isNaN()) {
            128
        } else {
            (pressure.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        }
        val buf = header(KIND_TOUCH_POINT, 7)
        buf.put((pointerId and 0xFF).toByte())
        buf.put(action.coerceIn(TOUCH_ACTION_DOWN, TOUCH_ACTION_CANCEL).toByte())
        buf.putShort(x.toShort())
        buf.putShort(y.toShort())
        buf.put(p.toByte())
        return buf.array()
    }

    fun heartbeat(): ByteArray = header(KIND_HEARTBEAT, 0).array()

    fun releaseAll(): ByteArray = header(KIND_RELEASE_ALL, 0).array()
}

/**
 * Native gaming-grade Remote PC client (`PC -> Android`).
 *
 * Uses `SurfaceView` + hardware `MediaCodec` (`KEY_LOW_LATENCY = 1` on Android 11+) for H.264
 * video decoding and low-latency `AudioTrack` (`PERFORMANCE_MODE_LOW_LATENCY`) for 48 kHz Opus
 * audio **without ever requesting audio focus**, protecting Listen Together (`MusicPlaybackService`).
 */
class NativeRemoteScreenActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CONFIG_JSON = "screen_stream_config_json"

        private const val COLOR_STAGE = 0xFF0D0F10.toInt()
        private const val COLOR_SURFACE = 0xEB1A1D21.toInt()
        private const val COLOR_SURFACE_ALT = 0xFF252A30.toInt()
        private const val COLOR_STROKE = 0x33FFFFFF
        private const val COLOR_ACCENT = 0xFFA6D957.toInt()
        private const val COLOR_ACCENT_INK = 0xFF11160A.toInt()
        private const val COLOR_INK = 0xFFF4F6F8.toInt()
        private const val COLOR_MUTED = 0xFFA1AAB2.toInt()
        private const val COLOR_BLUE = 0xFF58A6D8.toInt()
        private const val COLOR_WARN = 0xFFE5A93C.toInt()
        private const val COLOR_DANGER = 0xFFDC2626.toInt()

        private const val VIDEO_FLAG_KEYFRAME = 1 shl 0
        private const val VIDEO_FLAG_CODEC_CONFIG = 1 shl 1

        private const val HEARTBEAT_INTERVAL_MS = 150L
        private const val STATS_POLL_MS = 500L
        private const val ARMED_STOP_MS = 2400L

        @Volatile
        var onClosedListener: ((String) -> Unit)? = null
    }

    private data class MonitorItem(val id: String, val name: String)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val surfaceReady = AtomicBoolean(false)
    private val audioMuted = AtomicBoolean(false)
    private val pointerHeldCount = AtomicInteger(0)
    private val renderedFrames = AtomicInteger(0)
    private val lastDecodeMsBits = AtomicLong(0L)
    private val lastRenderMsBits = AtomicLong(0L)

    @Volatile
    private var videoSurface: Surface? = null

    @Volatile
    private var videoWidth: Int = 1920

    @Volatile
    private var videoHeight: Int = 1080

    @Volatile
    private var lastKeyframeRequestMs: Long = 0L

    @Volatile
    private var audioErrorStatus: String? = null

    @Volatile
    private var exitReason: String = "closed"

    private var configJsonRaw: String = ""
    private var hostName: String = "Remote PC"
    private var isViewOnly: Boolean = false
    private var isTrackpadMode: Boolean = false
    private var hudVisible: Boolean = true
    private var barCollapsed: Boolean = false
    private var chromeHidden: Boolean = false
    private var stopArmed: Boolean = false
    private val monitors = ArrayList<MonitorItem>()
    private var activeMonitorId: String = ""

    private var wifiLock: WifiManager.WifiLock? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    // UI references
    private lateinit var rootFrame: FrameLayout
    private lateinit var videoContainer: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var overlayFrame: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var hudPanel: LinearLayout
    private lateinit var bottomBarScroll: HorizontalScrollView
    private lateinit var bottomBar: LinearLayout
    private lateinit var barToggleBtn: ImageView
    private lateinit var chromeRestoreBtn: ImageView
    private lateinit var bottomBarRowView: LinearLayout
    private lateinit var statusBanner: TextView
    private lateinit var titleText: TextView
    private lateinit var statusPill: TextView
    private lateinit var routeBadge: TextView
    private lateinit var hudMetricsText: TextView
    private lateinit var btnMode: ImageView
    private lateinit var btnMute: ImageView
    private lateinit var btnHud: ImageView
    private lateinit var btnStop: ImageView
    private lateinit var btnMonitor: ImageView
    private lateinit var zoomResetBadge: TextView
    private lateinit var imeCaptureEdit: EditText

    // Insets
    private var insetLeftPx: Int = 0
    private var insetRightPx: Int = 0
    private var insetTopPx: Int = 0
    private var insetBottomPx: Int = 0

    // Touch / zoom / gesture state
    private lateinit var scaleDetector: ScaleGestureDetector
    private var zoomScale: Float = 1f
    private var panX: Float = 0f
    private var panY: Float = 0f
    private var lastTouchX: Float = 0f
    private var lastTouchY: Float = 0f
    private var touchDownX: Float = 0f
    private var touchDownY: Float = 0f
    private var touchDownTime: Long = 0L
    private var touchSlopPx: Float = 12f
    private var touchMoved: Boolean = false
    private var twoFingerActive: Boolean = false
    private var twoFingerMoved: Boolean = false
    private var lastPanFocusX: Float = 0f
    private var lastPanFocusY: Float = 0f
    private var lastScrollAccumY: Float = 0f
    private var longPressTriggered: Boolean = false
    private var suppressImeWatcher: Boolean = false
    private val activeTouchPointerIds = LinkedHashSet<Int>()
    private val lastTouchNormPos = HashMap<Int, Long>()
    private var physicalMouseDown: Boolean = false

    private fun clearLocalTouchState() {
        activeTouchPointerIds.clear()
        lastTouchNormPos.clear()
        physicalMouseDown = false
        pointerHeldCount.set(0)
    }

    private val dotoTypeface: Typeface by lazy {
        try {
            ResourcesCompat.getFont(this, R.font.doto)
                ?: Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        } catch (_: Throwable) {
            Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
    }

    private val longPressRunnable = Runnable {
        if (!isViewOnly && !isTrackpadMode && !touchMoved && !twoFingerActive && pointerHeldCount.get() > 0) {
            longPressTriggered = true
            ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(1, true))
            mainHandler.postDelayed({
                ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(1, false))
            }, 35L)
        }
    }

    private val disarmStopRunnable = Runnable {
        stopArmed = false
        updateStopButtonStyle()
    }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (!running.get()) return
            if (pointerHeldCount.get() > 0) {
                ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.heartbeat())
            }
            mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    private val statsPollRunnable = object : Runnable {
        private var lastCheckMs: Long = SystemClock.elapsedRealtime()
        override fun run() {
            if (!running.get()) return
            val nowMs = SystemClock.elapsedRealtime()
            val dtSec = max(0.2f, (nowMs - lastCheckMs) / 1000f)
            lastCheckMs = nowMs
            val measuredFps = renderedFrames.getAndSet(0) / dtSec
            pollNativeState(measuredFps)
            mainHandler.postDelayed(this, STATS_POLL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        touchSlopPx = ViewConfiguration.get(this).scaledTouchSlop.toFloat()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        configJsonRaw = intent.getStringExtra(EXTRA_CONFIG_JSON) ?: ""
        if (configJsonRaw.isBlank()) {
            exitReason = "missing_config"
            finish()
            return
        }
        val enrichedConfig = enrichConfigWithLocalIps(configJsonRaw)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                exitReason = "user_back"
                ScreenStreamNativeBridge.releaseAllInputs()
                ScreenStreamNativeBridge.stopClient()
                finish()
            }
        })

        buildUi()
        enterImmersiveMode()
        acquireWifiLock()

        running.set(true)
        val started = ScreenStreamNativeBridge.startClient(enrichedConfig)
        if (!started) {
            statusBanner.visibility = View.VISIBLE
            statusBanner.text = "Native Rust stream engine unavailable in this build."
            statusPill.text = "OFFLINE"
            updatePillTone(statusPill, COLOR_DANGER, Color.WHITE)
        } else {
            statusBanner.visibility = View.VISIBLE
            statusBanner.text = "Negotiating secure WebRTC stream..."
            startWorkerThreads()
            mainHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
            mainHandler.postDelayed(statsPollRunnable, STATS_POLL_MS)
        }
    }

    private fun enrichConfigWithLocalIps(raw: String): String {
        return try {
            val obj = JSONObject(raw)
            hostName = obj.optString("hostDeviceName", "").ifBlank {
                obj.optString("hostDeviceId", "Remote PC")
            }
            isViewOnly = obj.optString("mode", "control").equals("view_only", ignoreCase = true)
            val arr = JSONArray()
            for (ip in ScreenStreamNativeBridge.collectLocalIpv4Addresses()) {
                arr.put(ip)
            }
            obj.put("localIps", arr)
            obj.toString()
        } catch (_: Throwable) {
            raw
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).roundToInt()
    }

    private fun makePillBg(fill: Int, strokeColor: Int = COLOR_STROKE, radiusDp: Int = 999): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private fun makeActionButton(label: String, bg: Int = COLOR_SURFACE_ALT, fg: Int = COLOR_INK): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = makePillBg(bg, COLOR_STROKE, 999)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            isFocusable = true
            minHeight = dp(36)
        }
    }

    /** Stroke icon drawn from 24x24 SVG path data (same glyphs as the web viewer). */
    private class SvgIconDrawable(
        private val specs: List<Pair<Path, Boolean>>,
        private val color: Int,
        private val label: String? = null
    ) : Drawable() {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            this.color = this@SvgIconDrawable.color
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            this.color = this@SvgIconDrawable.color
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = this@SvgIconDrawable.color
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            val scale = min(b.width(), b.height()) / 24f
            canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.scale(scale, scale)
            stroke.strokeWidth = 2f
            for ((path, filled) in specs) {
                canvas.drawPath(path, if (filled) fill else stroke)
            }
            if (!label.isNullOrEmpty()) {
                textPaint.textSize = 6.8f
                canvas.drawText(label, 12f, 14.6f, textPaint)
            }
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) {
            stroke.alpha = alpha
            fill.alpha = alpha
            textPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            stroke.colorFilter = colorFilter
            fill.colorFilter = colorFilter
            textPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun iconSpecs(kind: String): Pair<List<Pair<String, Boolean>>, String?> {
        return when (kind) {
            "direct" -> listOf("M4 4l7.07 17 2.51-7.39L21 11.07z" to false) to null
            "touch" -> listOf(
                "M5 10.5a7 7 0 0 1 14 0" to false,
                "M8 10.5a4 4 0 0 1 8 0" to false,
                "M10 11v7a2 2 0 0 0 4 0v-7a2 2 0 0 0 -4 0z" to false
            ) to null
            "trackpad" -> listOf("M5.5 4h13A2.5 2.5 0 0 1 21 6.5v11a2.5 2.5 0 0 1-2.5 2.5h-13A2.5 2.5 0 0 1 3 17.5v-11A2.5 2.5 0 0 1 5.5 4z" to false, "M3 15h18" to false, "M12 15v5" to false) to null
            "esc" -> listOf("M5 5h14a3 3 0 0 1 3 3v8a3 3 0 0 1-3 3H5a3 3 0 0 1-3-3V8a3 3 0 0 1 3-3z" to false) to "ESC"
            "win" -> listOf("M4.5 3h6a1.5 1.5 0 0 1 1.5 1.5v6a1.5 1.5 0 0 1-1.5 1.5h-6A1.5 1.5 0 0 1 3 10.5v-6A1.5 1.5 0 0 1 4.5 3z" to false, "M13.5 3h6A1.5 1.5 0 0 1 21 4.5v6a1.5 1.5 0 0 1-1.5 1.5h-6a1.5 1.5 0 0 1-1.5-1.5v-6A1.5 1.5 0 0 1 13.5 3z" to false, "M4.5 13h6a1.5 1.5 0 0 1 1.5 1.5v6a1.5 1.5 0 0 1-1.5 1.5h-6A1.5 1.5 0 0 1 3 20.5v-6A1.5 1.5 0 0 1 4.5 13z" to false, "M13.5 13h6a1.5 1.5 0 0 1 1.5 1.5v6a1.5 1.5 0 0 1-1.5 1.5h-6a1.5 1.5 0 0 1-1.5-1.5v-6a1.5 1.5 0 0 1 1.5-1.5z" to false) to null
            "alttab" -> listOf("M5 7h9a2 2 0 0 1 2 2v7a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V9a2 2 0 0 1 2-2z" to false, "M8 7V5a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2h-3" to false) to null
            "rclick" -> listOf("M7 3h10a3 3 0 0 1 3 3v12a3 3 0 0 1-3 3H7a3 3 0 0 1-3-3V6a3 3 0 0 1 3-3z" to false, "M12 3v8" to false, "M4 11h16" to false) to null
            "keyboard" -> listOf("M4.5 5h15A2.5 2.5 0 0 1 22 7.5v9a2.5 2.5 0 0 1-2.5 2.5h-15A2.5 2.5 0 0 1 2 16.5v-9A2.5 2.5 0 0 1 4.5 5z" to false, "M6 9h.01" to false, "M10 9h.01" to false, "M14 9h.01" to false, "M18 9h.01" to false, "M8 15h8" to false) to null
            "monitor" -> listOf("M4.5 3h15A2.5 2.5 0 0 1 22 5.5v9a2.5 2.5 0 0 1-2.5 2.5h-15A2.5 2.5 0 0 1 2 14.5v-9A2.5 2.5 0 0 1 4.5 3z" to false, "M8 21h8" to false, "M12 17v4" to false) to null
            "audio_on" -> listOf("M11 5L6 9H2v6h4l5 4z" to false, "M15.5 8.5a5 5 0 0 1 0 7" to false, "M19.1 5a10 10 0 0 1 0 14" to false) to null
            "audio_off" -> listOf("M11 5L6 9H2v6h4l5 4z" to false, "M22 9l-6 6" to false, "M16 9l6 6" to false) to null
            "hud" -> listOf("M22 12h-4l-3 9L9 3l-3 9H2" to false) to null
            "stop" -> listOf("M8 6h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2z" to true) to null
            "chrome_hide" -> listOf("M8 3H5a2 2 0 0 0-2 2v3" to false, "M21 8V5a2 2 0 0 0-2-2h-3" to false, "M3 16v3a2 2 0 0 0 2 2h3" to false, "M16 21h3a2 2 0 0 0 2-2v-3" to false) to null
            "chrome_show" -> listOf("M5.5 4h13A2.5 2.5 0 0 1 21 6.5v11a2.5 2.5 0 0 1-2.5 2.5h-13A2.5 2.5 0 0 1 3 17.5v-11A2.5 2.5 0 0 1 5.5 4z" to false, "M3 9h18" to false, "M3 15h18" to false) to null
            else -> emptyList<Pair<String, Boolean>>() to null
        }
    }

    private fun makeIconDrawable(kind: String, color: Int): Drawable {
        val (raw, label) = iconSpecs(kind)
        val parsed = raw.mapNotNull { (d, filled) ->
            try {
                PathParser.createPathFromPathData(d)?.let { it to filled }
            } catch (_: Throwable) {
                null
            }
        }
        return SvgIconDrawable(parsed, color, label)
    }

    private fun setIcon(btn: ImageView, kind: String, color: Int) {
        btn.setImageDrawable(makeIconDrawable(kind, color))
    }

    private fun makeIconButton(
        kind: String,
        description: String,
        bg: Int = COLOR_SURFACE_ALT,
        fg: Int = COLOR_INK,
        strokeColor: Int = COLOR_STROKE
    ): ImageView {
        return ImageView(this).apply {
            setImageDrawable(makeIconDrawable(kind, fg))
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = description
            background = makePillBg(bg, strokeColor, 999)
            setPadding(dp(9), dp(9), dp(9), dp(9))
            isClickable = true
            isFocusable = true
            minimumWidth = dp(40)
            minimumHeight = dp(40)
        }
    }

    private fun setIconButtonStyle(btn: ImageView, kind: String, bg: Int, fg: Int, strokeColor: Int = COLOR_STROKE) {
        setIcon(btn, kind, fg)
        btn.background = makePillBg(bg, if (bg == COLOR_ACCENT || bg == COLOR_DANGER || bg == COLOR_BLUE) Color.TRANSPARENT else strokeColor, 999)
    }

    private fun applyChromeHidden() {
        val vis = if (chromeHidden) View.GONE else View.VISIBLE
        topBar.visibility = vis
        bottomBarRowView.visibility = vis
        hudPanel.visibility = if (chromeHidden || !hudVisible) View.GONE else View.VISIBLE
        chromeRestoreBtn.visibility = if (chromeHidden) View.VISIBLE else View.GONE
    }

    private fun toggleChromeHidden() {
        chromeHidden = !chromeHidden
        applyChromeHidden()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val isF11 = event.keyCode == KeyEvent.KEYCODE_F11 && !event.isCtrlPressed && !event.isAltPressed
            val isAltF = event.keyCode == KeyEvent.KEYCODE_F && event.isAltPressed && !event.isCtrlPressed && !event.isShiftPressed
            val isAltShiftH = event.keyCode == KeyEvent.KEYCODE_H && event.isAltPressed && event.isShiftPressed
            if (isF11 || isAltF) {
                toggleChromeHidden()
                return true
            }
            if (isAltShiftH) {
                btnHud.performClick()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(COLOR_STAGE)
            keepScreenOn = true
        }

        videoContainer = FrameLayout(this).apply {
            setBackgroundColor(COLOR_STAGE)
        }
        surfaceView = SurfaceView(this).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    videoSurface = holder.surface
                    surfaceReady.set(true)
                    ScreenStreamNativeBridge.requestKeyframe()
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    videoSurface = holder.surface
                    surfaceReady.set(true)
                    updateVideoSurfaceLayout()
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    surfaceReady.set(false)
                    videoSurface = null
                }
            })
        }
        videoContainer.addView(
            surfaceView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        rootFrame.addView(
            videoContainer,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )

        setupTouchHandlers()

        overlayFrame = FrameLayout(this)

        // Hidden IME capture EditText for typing Unicode + control keys onto PC
        imeCaptureEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_DONE
            alpha = 0f
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.TRANSPARENT)
            isCursorVisible = false
            layoutParams = FrameLayout.LayoutParams(dp(1), dp(1), Gravity.TOP or Gravity.START)
            setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) {
                    return@setOnKeyListener false
                }
                val pressed = event.action == KeyEvent.ACTION_DOWN
                val mapped = mapAndroidKeyToScancode(keyCode)
                if (mapped != null) {
                    ScreenStreamNativeBridge.sendInputPacket(
                        ScreenInputPacketEncoder.keyScancode(mapped.first, pressed, mapped.second)
                    )
                    return@setOnKeyListener true
                }
                false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (suppressImeWatcher || s == null || count <= 0) return
                    val added = s.subSequence(start, start + count).toString()
                    if (added.isNotEmpty() && !isViewOnly) {
                        ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.unicodeText(added))
                    }
                }

                override fun afterTextChanged(s: Editable?) {
                    if (suppressImeWatcher || s == null) return
                    if (s.length > 16) {
                        suppressImeWatcher = true
                        s.clear()
                        suppressImeWatcher = false
                    }
                }
            })
        }
        overlayFrame.addView(imeCaptureEdit)

        // Status banner centered when connecting / recovering
        statusBanner = TextView(this).apply {
            text = "Connecting..."
            setTextColor(COLOR_INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = makePillBg(COLOR_SURFACE, COLOR_STROKE, 18)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            gravity = Gravity.CENTER
            visibility = View.VISIBLE
        }
        overlayFrame.addView(
            statusBanner,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        // Top bar (cutout-safe)
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        titleText = TextView(this).apply {
            text = hostName
            setTextColor(COLOR_INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            background = makePillBg(COLOR_SURFACE, Color.TRANSPARENT, 999)
            setPadding(dp(12), dp(7), dp(12), dp(7))
        }
        topBar.addView(
            titleText,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            }
        )

        statusPill = TextView(this).apply {
            text = "CONNECTING"
            setTextColor(COLOR_ACCENT_INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = dotoTypeface
            background = makePillBg(COLOR_ACCENT, Color.TRANSPARENT, 999)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        topBar.addView(statusPill)

        overlayFrame.addView(
            topBar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )

        // Doto Telemetry HUD (top-end below top bar)
        hudPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = makePillBg(COLOR_SURFACE, COLOR_STROKE, 14)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        routeBadge = TextView(this).apply {
            text = "LAN"
            setTextColor(COLOR_ACCENT_INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = dotoTypeface
            background = makePillBg(COLOR_ACCENT, Color.TRANSPARENT, 999)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        hudMetricsText = TextView(this).apply {
            text = "0 FPS  0 ms  Dec 0.0  0.0%  H.264"
            setTextColor(COLOR_INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = dotoTypeface
            fontFeatureSettings = "tnum"
        }
        hudPanel.addView(routeBadge)
        hudPanel.addView(
            hudMetricsText,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        )
        overlayFrame.addView(
            hudPanel,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END)
        )

        // Zoom reset badge
        zoomResetBadge = makeActionButton("Reset 1.0x", COLOR_ACCENT, COLOR_ACCENT_INK).apply {
            visibility = View.GONE
            setOnClickListener { resetZoom() }
        }
        overlayFrame.addView(
            zoomResetBadge,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START)
        )

        // Bottom quick PC control bar (cutout-safe, non-overlapping Hide/Tools button)
        val bottomBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bottomBarScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = makePillBg(COLOR_SURFACE, COLOR_STROKE, 20)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        btnMode = makeIconButton("touch", "Input mode: Touch", COLOR_ACCENT, COLOR_ACCENT_INK).apply {
            setOnClickListener {
                mainHandler.removeCallbacks(longPressRunnable)
                clearLocalTouchState()
                ScreenStreamNativeBridge.releaseAllInputs()
                isTrackpadMode = !isTrackpadMode
                if (!isTrackpadMode && zoomScale > 1.01f) {
                    resetZoom()
                }
                contentDescription = if (isTrackpadMode) "Input mode: Trackpad" else "Input mode: Touch"
                setIconButtonStyle(
                    this,
                    if (isTrackpadMode) "trackpad" else "touch",
                    if (isTrackpadMode) COLOR_BLUE else COLOR_ACCENT,
                    COLOR_ACCENT_INK
                )
            }
        }
        addBarItem(btnMode)

        addBarItem(makeIconButton("esc", "Esc").apply {
            setOnClickListener { sendQuickKey(0x01, false) }
        })
        addBarItem(makeIconButton("win", "Win / Start").apply {
            setOnClickListener { sendQuickKey(0x5B, true) }
        })
        addBarItem(makeIconButton("alttab", "Alt+Tab").apply {
            setOnClickListener { sendAltTab() }
        })
        addBarItem(makeIconButton("rclick", "Right click").apply {
            setOnClickListener {
                if (isViewOnly) return@setOnClickListener
                ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(1, true))
                mainHandler.postDelayed({
                    ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(1, false))
                }, 35L)
            }
        })
        addBarItem(makeIconButton("keyboard", "Keyboard").apply {
            setOnClickListener { openImeKeyboard() }
        })

        btnMonitor = makeIconButton("monitor", "Display 1").apply {
            setOnClickListener { showMonitorPicker() }
        }
        addBarItem(btnMonitor)

        btnMute = makeIconButton("audio_on", "Audio on").apply {
            setOnClickListener {
                val muted = !audioMuted.get()
                audioMuted.set(muted)
                contentDescription = if (muted) "Audio muted" else "Audio on"
                setIconButtonStyle(
                    this,
                    if (muted) "audio_off" else "audio_on",
                    if (muted) COLOR_SURFACE else COLOR_SURFACE_ALT,
                    if (muted) COLOR_MUTED else COLOR_INK
                )
            }
        }
        addBarItem(btnMute)

        btnHud = makeIconButton("hud", "Toggle HUD (Alt+Shift+H)", COLOR_ACCENT, COLOR_ACCENT_INK).apply {
            setOnClickListener {
                hudVisible = !hudVisible
                hudPanel.visibility = if (hudVisible && !chromeHidden) View.VISIBLE else View.GONE
                setIconButtonStyle(
                    this,
                    "hud",
                    if (hudVisible) COLOR_ACCENT else COLOR_SURFACE_ALT,
                    if (hudVisible) COLOR_ACCENT_INK else COLOR_INK
                )
            }
        }
        addBarItem(btnHud)

        btnStop = makeIconButton("stop", "Stop", COLOR_SURFACE_ALT, COLOR_INK).apply {
            setOnClickListener { handleStopTap() }
        }
        addBarItem(btnStop)

        bottomBarScroll.addView(bottomBar)
        bottomBarRow.addView(
            bottomBarScroll,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        )

        barToggleBtn = makeIconButton("chrome_hide", "Hide controls (Alt+F / F11)", COLOR_SURFACE, COLOR_INK).apply {
            setOnClickListener { toggleChromeHidden() }
        }
        bottomBarRow.addView(
            barToggleBtn,
            LinearLayout.LayoutParams(dp(44), dp(44))
        )
        bottomBarRow.tag = "bottomBarRow"
        bottomBarRowView = bottomBarRow

        chromeRestoreBtn = makeIconButton("chrome_show", "Show controls (Alt+F / F11)", COLOR_SURFACE, COLOR_INK).apply {
            alpha = 0.55f
            visibility = View.GONE
            setOnClickListener { toggleChromeHidden() }
        }
        overlayFrame.addView(
            chromeRestoreBtn,
            FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(12)
                marginEnd = dp(12)
            }
        )
        overlayFrame.addView(
            bottomBarRow,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )

        rootFrame.addView(
            overlayFrame,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        setContentView(rootFrame)

        ViewCompat.setOnApplyWindowInsetsListener(overlayFrame) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars()
            )
            insetLeftPx = safe.left
            insetRightPx = safe.right
            insetTopPx = safe.top
            insetBottomPx = safe.bottom
            applySafeInsets()
            insets
        }
        ViewCompat.requestApplyInsets(overlayFrame)
    }

    private fun addBarItem(view: View) {
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = dp(6)
        }
        bottomBar.addView(view, lp)
    }

    private fun applySafeInsets() {
        val safeLeft = max(dp(12), insetLeftPx + dp(8))
        val safeRight = max(dp(12), insetRightPx + dp(8))
        val safeTop = max(dp(12), insetTopPx + dp(8))
        val safeBottom = max(dp(12), insetBottomPx + dp(8))

        topBar.setPadding(safeLeft, safeTop, safeRight, dp(6))

        (hudPanel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.topMargin = safeTop + dp(48)
            lp.marginEnd = safeRight
            hudPanel.layoutParams = lp
        }
        (chromeRestoreBtn.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.topMargin = safeTop + dp(4)
            lp.marginEnd = safeRight
            chromeRestoreBtn.layoutParams = lp
        }
        (zoomResetBadge.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.topMargin = safeTop + dp(48)
            lp.marginStart = safeLeft
            zoomResetBadge.layoutParams = lp
        }
        (overlayFrame.findViewWithTag<View>("bottomBarRow")?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.bottomMargin = safeBottom
            lp.marginStart = safeLeft
            lp.marginEnd = safeRight
            overlayFrame.findViewWithTag<View>("bottomBarRow")?.layoutParams = lp
        }
    }

    private fun updateVideoSurfaceLayout() {
        val parentW = videoContainer.width
        val parentH = videoContainer.height
        if (parentW <= 0 || parentH <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val vidAspect = videoWidth.toFloat() / videoHeight.toFloat()
        val boxAspect = parentW.toFloat() / parentH.toFloat()
        val targetW: Int
        val targetH: Int
        if (vidAspect > boxAspect) {
            targetW = parentW
            targetH = (parentW / vidAspect).roundToInt().coerceAtLeast(1)
        } else {
            targetH = parentH
            targetW = (parentH * vidAspect).roundToInt().coerceAtLeast(1)
        }
        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            surfaceView.layoutParams = lp
        }
    }

    private fun resetZoom() {
        zoomScale = 1f
        panX = 0f
        panY = 0f
        applyZoomTransform()
    }

    private fun applyZoomTransform() {
        val maxPanX = (videoContainer.width * (zoomScale - 1f)) * 0.5f
        val maxPanY = (videoContainer.height * (zoomScale - 1f)) * 0.5f
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)
        surfaceView.scaleX = zoomScale
        surfaceView.scaleY = zoomScale
        surfaceView.translationX = panX
        surfaceView.translationY = panY
        zoomResetBadge.visibility = if (zoomScale > 1.05f) View.VISIBLE else View.GONE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchHandlers() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomScale = (zoomScale * detector.scaleFactor).coerceIn(1f, 3f)
                applyZoomTransform()
                return true
            }
        })

        videoContainer.setOnTouchListener { _, event ->
            val isPhysicalMouse =
                event.pointerCount > 0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE

            // Case A: Native multi-touch mode (1 to 10 contacts sent directly to Windows host).
            if (!isViewOnly && !isTrackpadMode && !isPhysicalMouse) {
                mainHandler.removeCallbacks(longPressRunnable)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (activeTouchPointerIds.isNotEmpty()) {
                            cancelActiveTouchPointers()
                        }
                        val idx = event.actionIndex
                        val pid = event.getPointerId(idx) and 0xFF
                        activeTouchPointerIds.add(pid)
                        pointerHeldCount.set(activeTouchPointerIds.size)
                        sendTouchPointForIndex(event, idx, ScreenInputPacketEncoder.TOUCH_ACTION_DOWN)
                    }

                    MotionEvent.ACTION_POINTER_DOWN -> {
                        val idx = event.actionIndex
                        val pid = event.getPointerId(idx) and 0xFF
                        if (activeTouchPointerIds.size < 10 || activeTouchPointerIds.contains(pid)) {
                            activeTouchPointerIds.add(pid)
                            pointerHeldCount.set(activeTouchPointerIds.size)
                            sendTouchPointForIndex(event, idx, ScreenInputPacketEncoder.TOUCH_ACTION_DOWN)
                        }
                    }

                    MotionEvent.ACTION_MOVE -> {
                        for (i in 0 until event.pointerCount) {
                            val pid = event.getPointerId(i) and 0xFF
                            if (activeTouchPointerIds.contains(pid)) {
                                sendTouchPointForIndex(
                                    event,
                                    i,
                                    ScreenInputPacketEncoder.TOUCH_ACTION_MOVE,
                                    dedupMove = true
                                )
                            }
                        }
                    }

                    MotionEvent.ACTION_POINTER_UP -> {
                        val idx = event.actionIndex
                        val pid = event.getPointerId(idx) and 0xFF
                        if (activeTouchPointerIds.remove(pid)) {
                            sendTouchPointForIndex(event, idx, ScreenInputPacketEncoder.TOUCH_ACTION_UP)
                            lastTouchNormPos.remove(pid)
                            pointerHeldCount.set(activeTouchPointerIds.size)
                        }
                    }

                    MotionEvent.ACTION_UP -> {
                        val idx = event.actionIndex
                        val pid = event.getPointerId(idx) and 0xFF
                        if (activeTouchPointerIds.remove(pid)) {
                            sendTouchPointForIndex(event, idx, ScreenInputPacketEncoder.TOUCH_ACTION_UP)
                            lastTouchNormPos.remove(pid)
                        }
                        if (activeTouchPointerIds.isNotEmpty()) {
                            cancelActiveTouchPointers()
                        } else {
                            clearLocalTouchState()
                        }
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        cancelActiveTouchPointers()
                        clearLocalTouchState()
                        ScreenStreamNativeBridge.releaseAllInputs()
                    }
                }
                return@setOnTouchListener true
            }

            // Case B: Physical mouse connected in Touch mode still emits mouse events.
            if (!isViewOnly && !isTrackpadMode && isPhysicalMouse) {
                mainHandler.removeCallbacks(longPressRunnable)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        physicalMouseDown = true
                        pointerHeldCount.set(1)
                        sendNormalizedMoveAbs(event.x, event.y)
                        ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(0, true))
                    }
                    MotionEvent.ACTION_MOVE -> {
                        sendNormalizedMoveAbs(event.x, event.y)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (physicalMouseDown) {
                            ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(0, false))
                        }
                        physicalMouseDown = false
                        pointerHeldCount.set(0)
                        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                            ScreenStreamNativeBridge.releaseAllInputs()
                        }
                    }
                }
                return@setOnTouchListener true
            }

            // Case C: View-Only or Trackpad mode (keep local pinch-zoom and cursor control intact).
            scaleDetector.onTouchEvent(event)
            if (isViewOnly && event.pointerCount < 2) {
                return@setOnTouchListener true
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = event.x
                    touchDownY = event.y
                    lastTouchX = event.x
                    lastTouchY = event.y
                    touchDownTime = SystemClock.uptimeMillis()
                    touchMoved = false
                    twoFingerActive = false
                    twoFingerMoved = false
                    longPressTriggered = false
                    pointerHeldCount.incrementAndGet()

                    if (!isViewOnly && !isTrackpadMode) {
                        sendNormalizedMoveAbs(event.x, event.y)
                        ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(0, true))
                        mainHandler.postDelayed(longPressRunnable, 480L)
                    }
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    twoFingerActive = true
                    twoFingerMoved = false
                    lastPanFocusX = (event.getX(0) + event.getX(min(1, event.pointerCount - 1))) * 0.5f
                    lastPanFocusY = (event.getY(0) + event.getY(min(1, event.pointerCount - 1))) * 0.5f
                    lastScrollAccumY = 0f
                    if (!isViewOnly && !isTrackpadMode) {
                        if (pointerHeldCount.get() > 0) {
                            pointerHeldCount.decrementAndGet()
                        }
                        ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(0, false))
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount >= 2) {
                        twoFingerActive = true
                        val fx = (event.getX(0) + event.getX(1)) * 0.5f
                        val fy = (event.getY(0) + event.getY(1)) * 0.5f
                        val dx = fx - lastPanFocusX
                        val dy = fy - lastPanFocusY
                        lastPanFocusX = fx
                        lastPanFocusY = fy
                        if (hypot(dx.toDouble(), dy.toDouble()) > 2.0) {
                            twoFingerMoved = true
                        }
                        if (zoomScale > 1.05f && !scaleDetector.isInProgress) {
                            panX += dx
                            panY += dy
                            applyZoomTransform()
                        } else if (!isViewOnly && isTrackpadMode && !scaleDetector.isInProgress) {
                            lastScrollAccumY += dy
                            if (abs(lastScrollAccumY) >= 10f) {
                                val step = (lastScrollAccumY * 2.2f).roundToInt()
                                lastScrollAccumY = 0f
                                ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.scroll(0, step))
                            }
                        }
                        return@setOnTouchListener true
                    }

                    if (twoFingerActive || isViewOnly) return@setOnTouchListener true
                    val dx = event.x - lastTouchX
                    val dy = event.y - lastTouchY
                    lastTouchX = event.x
                    lastTouchY = event.y
                    if (!touchMoved && hypot((event.x - touchDownX).toDouble(), (event.y - touchDownY).toDouble()) > touchSlopPx) {
                        touchMoved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (isTrackpadMode) {
                        ScreenStreamNativeBridge.sendInputPacket(
                            ScreenInputPacketEncoder.moveRel((dx * 1.35f).roundToInt(), (dy * 1.35f).roundToInt())
                        )
                    } else if (!longPressTriggered) {
                        sendNormalizedMoveAbs(event.x, event.y)
                    }
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    if (!isViewOnly && isTrackpadMode && !twoFingerMoved && event.pointerCount == 2) {
                        ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(1, true))
                        mainHandler.postDelayed({
                            ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(1, false))
                        }, 30L)
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (event.pointerCount <= 1 || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        pointerHeldCount.set(0)
                    } else if (pointerHeldCount.get() > 0) {
                        pointerHeldCount.decrementAndGet()
                    }
                    val elapsed = SystemClock.uptimeMillis() - touchDownTime
                    if (!isViewOnly) {
                        if (isTrackpadMode) {
                            if (!twoFingerActive && !touchMoved && elapsed < 260L) {
                                ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(0, true))
                                mainHandler.postDelayed({
                                    ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(0, false))
                                }, 30L)
                            }
                        } else if (!longPressTriggered) {
                            ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.mouseBtn(0, false))
                        }
                    }
                    if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        pointerHeldCount.set(0)
                        ScreenStreamNativeBridge.releaseAllInputs()
                    }
                    twoFingerActive = false
                }
            }
            true
        }
    }

    private fun normalizeContainerPoint(containerX: Float, containerY: Float): Pair<Float, Float>? {
        val w = surfaceView.width.toFloat()
        val h = surfaceView.height.toFloat()
        if (w <= 0f || h <= 0f) return null
        // Map touch coordinates inside zoomed/panned SurfaceView bounds
        val centerX = videoContainer.width * 0.5f + panX
        val centerY = videoContainer.height * 0.5f + panY
        val localX = ((containerX - centerX) / zoomScale) + (w * 0.5f)
        val localY = ((containerY - centerY) / zoomScale) + (h * 0.5f)
        val nx = (localX / w).coerceIn(0f, 1f)
        val ny = (localY / h).coerceIn(0f, 1f)
        return nx to ny
    }

    private fun sendNormalizedMoveAbs(containerX: Float, containerY: Float) {
        val norm = normalizeContainerPoint(containerX, containerY) ?: return
        ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.moveAbs(norm.first, norm.second))
    }

    private fun sendTouchPointForIndex(
        event: MotionEvent,
        index: Int,
        action: Int,
        dedupMove: Boolean = false
    ) {
        if (index < 0 || index >= event.pointerCount) return
        val pid = event.getPointerId(index) and 0xFF
        val norm = normalizeContainerPoint(event.getX(index), event.getY(index)) ?: return
        val qx = (norm.first * 65535f).roundToInt().coerceIn(0, 65535)
        val qy = (norm.second * 65535f).roundToInt().coerceIn(0, 65535)
        val packed = (qx.toLong() shl 32) or (qy.toLong() and 0xFFFF_FFFFL)
        if (dedupMove && lastTouchNormPos[pid] == packed) {
            return
        }
        lastTouchNormPos[pid] = packed
        val pressure = try {
            event.getPressure(index)
        } catch (_: Throwable) {
            0.5f
        }
        ScreenStreamNativeBridge.sendInputPacket(
            ScreenInputPacketEncoder.touchPoint(pid, action, norm.first, norm.second, pressure)
        )
    }

    private fun cancelActiveTouchPointers() {
        val ids = activeTouchPointerIds.toList()
        for (pid in ids) {
            val packed = lastTouchNormPos[pid]
            val nx = if (packed != null) ((packed ushr 32).toInt() / 65535f) else 0f
            val ny = if (packed != null) ((packed and 0xFFFF_FFFFL).toInt() / 65535f) else 0f
            ScreenStreamNativeBridge.sendInputPacket(
                ScreenInputPacketEncoder.touchPoint(
                    pid,
                    ScreenInputPacketEncoder.TOUCH_ACTION_CANCEL,
                    nx,
                    ny,
                    0f
                )
            )
        }
        clearLocalTouchState()
    }

    private fun sendQuickKey(scancode: Int, extended: Boolean) {
        if (isViewOnly) return
        ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.keyScancode(scancode, true, extended))
        mainHandler.postDelayed({
            ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.keyScancode(scancode, false, extended))
        }, 35L)
    }

    private fun sendAltTab() {
        if (isViewOnly) return
        ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.keyScancode(0x38, true, false))
        ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.keyScancode(0x0F, true, false))
        mainHandler.postDelayed({
            ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.keyScancode(0x0F, false, false))
            ScreenStreamNativeBridge.sendInputPacket(ScreenInputPacketEncoder.keyScancode(0x38, false, false))
        }, 45L)
    }

    private fun openImeKeyboard() {
        if (isViewOnly) return
        suppressImeWatcher = true
        imeCaptureEdit.setText("")
        suppressImeWatcher = false
        imeCaptureEdit.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(imeCaptureEdit, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun mapAndroidKeyToScancode(keyCode: Int): Pair<Int, Boolean>? {
        return when (keyCode) {
            KeyEvent.KEYCODE_ESCAPE -> 0x01 to false
            KeyEvent.KEYCODE_DEL -> 0x0E to false
            KeyEvent.KEYCODE_TAB -> 0x0F to false
            KeyEvent.KEYCODE_ENTER -> 0x1C to false
            KeyEvent.KEYCODE_DPAD_UP -> 0x48 to true
            KeyEvent.KEYCODE_DPAD_DOWN -> 0x50 to true
            KeyEvent.KEYCODE_DPAD_LEFT -> 0x4B to true
            KeyEvent.KEYCODE_DPAD_RIGHT -> 0x4D to true
            KeyEvent.KEYCODE_FORWARD_DEL -> 0x53 to true
            KeyEvent.KEYCODE_MOVE_HOME -> 0x47 to true
            KeyEvent.KEYCODE_MOVE_END -> 0x4F to true
            else -> null
        }
    }

    private fun showMonitorPicker() {
        if (monitors.isEmpty()) {
            ScreenStreamNativeBridge.selectMonitor("PRIMARY")
            return
        }
        val labels = monitors.map { it.name.ifBlank { it.id } }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select Display")
            .setItems(labels) { _, idx ->
                val picked = monitors.getOrNull(idx) ?: return@setItems
                activeMonitorId = picked.id
                btnMonitor.contentDescription = picked.name.ifBlank { "Display ${idx + 1}" }
                ScreenStreamNativeBridge.selectMonitor(picked.id)
            }
            .show()
    }

    private fun updateStopButtonStyle() {
        if (stopArmed) {
            btnStop.contentDescription = "Tap again to stop"
            setIconButtonStyle(btnStop, "stop", COLOR_DANGER, Color.WHITE)
        } else {
            btnStop.contentDescription = "Stop"
            setIconButtonStyle(btnStop, "stop", COLOR_SURFACE_ALT, COLOR_INK)
        }
    }

    private fun handleStopTap() {
        if (!stopArmed) {
            stopArmed = true
            updateStopButtonStyle()
            mainHandler.removeCallbacks(disarmStopRunnable)
            mainHandler.postDelayed(disarmStopRunnable, ARMED_STOP_MS)
            return
        }
        mainHandler.removeCallbacks(disarmStopRunnable)
        exitReason = "user_stopped"
        ScreenStreamNativeBridge.releaseAllInputs()
        ScreenStreamNativeBridge.stopClient()
        finish()
    }

    private fun updatePillTone(view: TextView, bg: Int, fg: Int) {
        view.background = makePillBg(bg, Color.TRANSPARENT, 999)
        view.setTextColor(fg)
    }

    private fun pollNativeState(measuredFps: Float) {
        val raw = ScreenStreamNativeBridge.getStateJson()
        if (raw.isBlank() || raw == "{}") return
        try {
            val obj = JSONObject(raw)
            val state = obj.optString("state", "idle")
            val routeTier = obj.optString("route_tier", "unknown").uppercase()
            val rttMs = obj.optDouble("net_rtt_ms", 0.0)
            val lossPct = obj.optDouble("packet_loss_pct", 0.0)
            val bitrateKbps = obj.optInt("bitrate_kbps", 0)
            val codec = obj.optString("active_codec", "H.264")
            val hostFps = obj.optDouble("fps", 0.0).toFloat()
            val displayFps = if (measuredFps > 0.5f) measuredFps else hostFps
            val decMs = java.lang.Double.longBitsToDouble(lastDecodeMsBits.get())
            val capMs = obj.optDouble("capture_ms", 0.0)
            val encMs = obj.optDouble("encode_ms", 0.0)

            when (state) {
                "streaming" -> {
                    statusPill.text = "LIVE"
                    updatePillTone(statusPill, COLOR_ACCENT, COLOR_ACCENT_INK)
                    statusBanner.visibility = View.GONE
                }
                "waiting_host_confirm" -> {
                    statusPill.text = "CONFIRM"
                    updatePillTone(statusPill, COLOR_WARN, COLOR_ACCENT_INK)
                    statusBanner.visibility = View.VISIBLE
                    statusBanner.text = "Waiting for Host to allow this session..."
                }
                "recovering" -> {
                    statusPill.text = "RECOVERING"
                    updatePillTone(statusPill, COLOR_WARN, COLOR_ACCENT_INK)
                    statusBanner.visibility = View.VISIBLE
                    statusBanner.text = "Reconnecting stream after network change..."
                }
                "declined", "revoked", "error" -> {
                    val reason = if (obj.isNull("last_error")) state else obj.optString("last_error", state).ifBlank { state }
                    statusPill.text = state.uppercase()
                    updatePillTone(statusPill, COLOR_DANGER, Color.WHITE)
                    statusBanner.visibility = View.VISIBLE
                    statusBanner.text = "Stream ended: $reason"
                }
                else -> {
                    val lastErr = if (obj.isNull("last_error")) "" else obj.optString("last_error", "").trim()
                    statusPill.text = when (state) {
                        "offer_sent" -> "OFFER"
                        "ice_checking" -> "ICE"
                        else -> "CONNECTING"
                    }
                    updatePillTone(statusPill, COLOR_BLUE, COLOR_ACCENT_INK)
                    statusBanner.visibility = View.VISIBLE
                    statusBanner.text = when {
                        lastErr.isNotBlank() && lastErr != "null" -> "$state: $lastErr"
                        state == "offer_sent" -> "Offer sent, waiting for Host SDP answer..."
                        state == "ice_checking" -> "Answer received, checking direct ICE/UDP path..."
                        state == "negotiating" -> "Creating WebRTC offer..."
                        else -> "Negotiating secure WebRTC stream ($state)..."
                    }
                }
            }

            val badgeText = when (routeTier) {
                "LAN" -> "LAN"
                "P2P" -> "P2P"
                "RELAY" -> "RELAY"
                else -> "AUTO"
            }
            val badgeBg = when (badgeText) {
                "LAN" -> COLOR_ACCENT
                "P2P" -> COLOR_BLUE
                "RELAY" -> COLOR_WARN
                else -> COLOR_SURFACE_ALT
            }
            routeBadge.text = badgeText
            updatePillTone(routeBadge, badgeBg, if (badgeText == "AUTO") COLOR_INK else COLOR_ACCENT_INK)

            val baseHud = String.format(
                "%d FPS  %d ms  Dec %.1f  %.1f%%  %d kbps  %s",
                displayFps.roundToInt(),
                rttMs.roundToInt(),
                decMs,
                lossPct,
                bitrateKbps,
                codec
            )
            hudMetricsText.text = if (capMs > 0.0 || encMs > 0.0) {
                baseHud + String.format("  Cap/Enc %.1f/%.1fms", capMs, encMs)
            } else {
                baseHud
            }

            val monArr = obj.optJSONArray("monitors")
            if (monArr != null && monArr.length() > 0) {
                val parsed = ArrayList<MonitorItem>(monArr.length())
                for (i in 0 until monArr.length()) {
                    val m = monArr.optJSONObject(i) ?: continue
                    val id = m.optString("id", "PRIMARY")
                    val name = m.optString("name", "Display ${i + 1}")
                    parsed.add(MonitorItem(id, name))
                }
                if (parsed.size != monitors.size) {
                    monitors.clear()
                    monitors.addAll(parsed)
                    if (activeMonitorId.isEmpty() && monitors.isNotEmpty()) {
                        activeMonitorId = monitors[0].id
                        btnMonitor.contentDescription = monitors[0].name
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun startWorkerThreads() {
        videoThread = Thread({ runVideoDecodeLoop() }, "MyServer-ScreenVideo").apply {
            isDaemon = true
            start()
        }
        audioThread = Thread({ runAudioPlaybackLoop() }, "MyServer-ScreenAudio").apply {
            isDaemon = true
            start()
        }
    }

    private fun requestKeyframeThrottled() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyframeRequestMs >= 500L) {
            lastKeyframeRequestMs = now
            ScreenStreamNativeBridge.requestKeyframe()
        }
    }

    private fun parseSpsDimensions(annexB: ByteArray, offset: Int, len: Int): Pair<Int, Int>? {
        val end = (offset + len).coerceAtMost(annexB.size)
        var i = offset
        while (i + 4 < end) {
            val scLen = when {
                annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() && annexB[i + 2] == 1.toByte() -> 3
                i + 4 < end && annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() &&
                    annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte() -> 4
                else -> 0
            }
            if (scLen == 0) {
                i++
                continue
            }
            val nalStart = i + scLen
            if (nalStart >= end) break
            val nalType = annexB[nalStart].toInt() and 0x1F
            var nalEnd = end
            var j = nalStart + 1
            while (j + 3 < end) {
                if (annexB[j] == 0.toByte() && annexB[j + 1] == 0.toByte() &&
                    (annexB[j + 2] == 1.toByte() || (j + 3 < end && annexB[j + 2] == 0.toByte() && annexB[j + 3] == 1.toByte()))
                ) {
                    nalEnd = j
                    break
                }
                j++
            }
            if (nalType == 7 && nalEnd - nalStart >= 4) {
                return try {
                    parseSpsRbsp(annexB, nalStart + 1, nalEnd)
                } catch (_: Throwable) {
                    null
                }
            }
            i = nalEnd
        }
        return null
    }

    private fun parseSpsRbsp(data: ByteArray, start: Int, end: Int): Pair<Int, Int>? {
        val rbsp = ArrayList<Int>(end - start)
        var zeros = 0
        for (idx in start until end) {
            val b = data[idx].toInt() and 0xFF
            if (zeros == 2 && b == 3) {
                zeros = 0
                continue
            }
            rbsp.add(b)
            zeros = if (b == 0) zeros + 1 else 0
        }
        var bitPos = 0
        val totalBits = rbsp.size * 8
        fun readBits(count: Int): Int {
            var v = 0
            for (k in 0 until count) {
                if (bitPos >= totalBits) return -1
                val byteIdx = bitPos ushr 3
                val shift = 7 - (bitPos and 7)
                v = (v shl 1) or ((rbsp[byteIdx] ushr shift) and 1)
                bitPos++
            }
            return v
        }
        fun readUe(): Int {
            var leadingZeros = 0
            while (true) {
                val b = readBits(1)
                if (b < 0) return -1
                if (b == 1) break
                leadingZeros++
                if (leadingZeros > 31) return -1
            }
            if (leadingZeros == 0) return 0
            val tail = readBits(leadingZeros)
            if (tail < 0) return -1
            return (1 shl leadingZeros) - 1 + tail
        }
        fun readSe(): Int {
            val u = readUe()
            if (u < 0) return 0
            return if ((u and 1) == 1) (u + 1) / 2 else -(u / 2)
        }

        val profileIdc = readBits(8)
        if (profileIdc < 0) return null
        if (readBits(8) < 0) return null // constraint flags
        if (readBits(8) < 0) return null // level_idc
        if (readUe() < 0) return null // seq_parameter_set_id

        var chromaFormatIdc = 1
        if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122 || profileIdc == 244 ||
            profileIdc == 44 || profileIdc == 83 || profileIdc == 86 || profileIdc == 118 ||
            profileIdc == 128 || profileIdc == 138 || profileIdc == 139 || profileIdc == 134 || profileIdc == 135
        ) {
            chromaFormatIdc = readUe()
            if (chromaFormatIdc == 3) {
                readBits(1) // separate_colour_plane_flag
            }
            readUe() // bit_depth_luma_minus8
            readUe() // bit_depth_chroma_minus8
            readBits(1) // qpprime_y_zero_transform_bypass_flag
            val scalingMatrixPresent = readBits(1)
            if (scalingMatrixPresent == 1) {
                val count = if (chromaFormatIdc != 3) 8 else 12
                for (i in 0 until count) {
                    if (readBits(1) == 1) {
                        val sizeOfList = if (i < 6) 16 else 64
                        var lastScale = 8
                        var nextScale = 8
                        for (j in 0 until sizeOfList) {
                            if (nextScale != 0) {
                                val delta = readSe()
                                nextScale = (lastScale + delta + 256) % 256
                            }
                            lastScale = if (nextScale == 0) lastScale else nextScale
                        }
                    }
                }
            }
        }

        if (readUe() < 0) return null // log2_max_frame_num_minus4
        val picOrderCntType = readUe()
        if (picOrderCntType == 0) {
            if (readUe() < 0) return null
        } else if (picOrderCntType == 1) {
            readBits(1)
            readSe()
            readSe()
            val numRef = readUe()
            if (numRef < 0) return null
            for (i in 0 until numRef) readSe()
        }
        if (readUe() < 0) return null // max_num_ref_frames
        readBits(1) // gaps_in_frame_num_value_allowed_flag
        val picWidthMbsMinus1 = readUe()
        val picHeightMapUnitsMinus1 = readUe()
        val frameMbsOnly = readBits(1)
        if (picWidthMbsMinus1 < 0 || picHeightMapUnitsMinus1 < 0 || frameMbsOnly < 0) return null
        if (frameMbsOnly == 0) readBits(1) // mb_adaptive_frame_field_flag
        readBits(1) // direct_8x8_inference_flag
        val croppingFlag = readBits(1)
        var cropL = 0
        var cropR = 0
        var cropT = 0
        var cropB = 0
        if (croppingFlag == 1) {
            cropL = readUe().coerceAtLeast(0)
            cropR = readUe().coerceAtLeast(0)
            cropT = readUe().coerceAtLeast(0)
            cropB = readUe().coerceAtLeast(0)
        }
        val cropUnitX = if (chromaFormatIdc == 0) 1 else if (chromaFormatIdc == 3) 1 else 2
        val cropUnitY = (if (chromaFormatIdc == 0 || chromaFormatIdc == 3) 1 else 2) * (2 - frameMbsOnly)
        val width = (picWidthMbsMinus1 + 1) * 16 - (cropL + cropR) * cropUnitX
        val height = (2 - frameMbsOnly) * (picHeightMapUnitsMinus1 + 1) * 16 - (cropT + cropB) * cropUnitY
        return if (width in 16..7680 && height in 16..4320) Pair(width, height) else null
    }

    private fun runVideoDecodeLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Throwable) {
        }
        var decoder: MediaCodec? = null
        var decoderConfigured = false
        var waitingForKeyOrConfig = true
        var consecutiveDropped = 0
        val bufInfo = MediaCodec.BufferInfo()

        try {
            while (running.get()) {
                val surface = videoSurface
                if (!surfaceReady.get() || surface == null || !surface.isValid) {
                    if (decoder != null) {
                        releaseCodecQuietly(decoder)
                        decoder = null
                        decoderConfigured = false
                        waitingForKeyOrConfig = true
                    }
                    SystemClock.sleep(16L)
                    continue
                }

                if (decoder == null) {
                    decoder = try {
                        MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    } catch (err: Throwable) {
                        Log.e("MyServer:ScreenStream", "Failed to create AVC decoder", err)
                        SystemClock.sleep(100L)
                        continue
                    }
                    decoderConfigured = false
                    waitingForKeyOrConfig = true
                }

                val packet = ScreenStreamNativeBridge.pollVideoFrame()
                if (packet == null || packet.size <= 12) {
                    drainDecoderOutputs(decoder, decoderConfigured, bufInfo)
                    SystemClock.sleep(1L)
                    continue
                }

                val headerBuf = ByteBuffer.wrap(packet, 0, 12).order(ByteOrder.BIG_ENDIAN)
                val ptsUs = headerBuf.long
                val flags = headerBuf.int
                val payloadLen = packet.size - 12
                val isConfig = (flags and VIDEO_FLAG_CODEC_CONFIG) != 0
                val isKey = (flags and VIDEO_FLAG_KEYFRAME) != 0

                if (!decoderConfigured) {
                    if (!isConfig && !isKey) {
                        consecutiveDropped++
                        if (consecutiveDropped >= 30) {
                            consecutiveDropped = 0
                            requestKeyframeThrottled()
                        }
                        continue
                    }
                    val spsDims = parseSpsDimensions(packet, 12, payloadLen)
                    if (spsDims != null) {
                        videoWidth = spsDims.first
                        videoHeight = spsDims.second
                        mainHandler.post { updateVideoSurfaceLayout() }
                    }
                    val format = MediaFormat.createVideoFormat(
                        MediaFormat.MIMETYPE_VIDEO_AVC,
                        videoWidth,
                        videoHeight
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        try {
                            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        } catch (_: Throwable) {
                        }
                    }
                    try {
                        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                    } catch (_: Throwable) {
                    }
                    try {
                        decoder.configure(format, surface, null, 0)
                        decoder.start()
                        decoderConfigured = true
                        waitingForKeyOrConfig = false
                        consecutiveDropped = 0
                    } catch (err: Throwable) {
                        Log.e("MyServer:ScreenStream", "AVC decoder configure/start failed", err)
                        releaseCodecQuietly(decoder)
                        decoder = null
                        requestKeyframeThrottled()
                        SystemClock.sleep(80L)
                        continue
                    }
                }

                if (waitingForKeyOrConfig && !isConfig && !isKey) {
                    consecutiveDropped++
                    if (consecutiveDropped >= 30) {
                        consecutiveDropped = 0
                        requestKeyframeThrottled()
                    }
                    continue
                }
                if (isKey || isConfig) {
                    waitingForKeyOrConfig = false
                    consecutiveDropped = 0
                }

                val t0 = System.nanoTime()
                try {
                    val inIdx = decoder.dequeueInputBuffer(4_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null && inBuf.capacity() >= payloadLen) {
                            inBuf.clear()
                            inBuf.put(packet, 12, payloadLen)
                            val codecFlags = when {
                                isConfig && !isKey -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                isKey -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                                else -> 0
                            }
                            decoder.queueInputBuffer(inIdx, 0, payloadLen, ptsUs, codecFlags)
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                        }
                    } else {
                        consecutiveDropped++
                        if (consecutiveDropped >= 30) {
                            consecutiveDropped = 0
                            requestKeyframeThrottled()
                        }
                    }
                } catch (err: Throwable) {
                    Log.e("MyServer:ScreenStream", "AVC decoder input error, requesting keyframe", err)
                    releaseCodecQuietly(decoder)
                    decoder = null
                    decoderConfigured = false
                    waitingForKeyOrConfig = true
                    consecutiveDropped = 0
                    requestKeyframeThrottled()
                    continue
                }

                val drained = drainDecoderOutputs(decoder, true, bufInfo)
                if (drained > 0) {
                    val decMs = (System.nanoTime() - t0) / 1_000_000.0
                    lastDecodeMsBits.set(java.lang.Double.doubleToLongBits(decMs))
                }
            }
        } finally {
            releaseCodecQuietly(decoder)
        }
    }

    private fun drainDecoderOutputs(
        decoder: MediaCodec?,
        configured: Boolean,
        bufInfo: MediaCodec.BufferInfo
    ): Int {
        if (decoder == null || !configured) return 0
        var count = 0
        try {
            while (true) {
                val outIdx = decoder.dequeueOutputBuffer(bufInfo, 0L)
                when {
                    outIdx >= 0 -> {
                        val r0 = System.nanoTime()
                        decoder.releaseOutputBuffer(outIdx, true)
                        val renderMs = (System.nanoTime() - r0) / 1_000_000.0
                        lastRenderMsBits.set(java.lang.Double.doubleToLongBits(renderMs))
                        renderedFrames.incrementAndGet()
                        count++
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = decoder.outputFormat
                        val w = fmt.getInteger(MediaFormat.KEY_WIDTH)
                        val h = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        if (w > 0 && h > 0) {
                            videoWidth = w
                            videoHeight = h
                            mainHandler.post { updateVideoSurfaceLayout() }
                        }
                    }
                    else -> break
                }
            }
        } catch (_: Throwable) {
        }
        return count
    }

    /**
     * Decodes Opus 48 kHz stereo packets directly into a low-latency `AudioTrack`.
     * Hard lock: never requests audio focus so Listen Together (`MusicPlaybackService`)
     * continues running undisturbed.
     */
    private fun runAudioPlaybackLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }

        val sampleRate = 48_000
        val channelMask = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding).coerceAtLeast(3840)

        var audioTrack: AudioTrack? = null
        var opusDecoder: MediaCodec? = null
        val bufInfo = MediaCodec.BufferInfo()

        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .setEncoding(encoding)
                .build()
            val trackBuilder = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            audioTrack = trackBuilder.build()
            if (audioTrack?.state != AudioTrack.STATE_INITIALIZED) {
                audioErrorStatus = "AudioTrack init failed"
                Log.e("MyServer:ScreenStream", "AudioTrack failed to initialize")
                mainHandler.post {
                    if (running.get() && !audioMuted.get() && ::statusBanner.isInitialized) {
                        statusBanner.visibility = View.VISIBLE
                        statusBanner.text = audioErrorStatus ?: "Audio unavailable"
                    }
                }
                return
            }
            audioTrack?.play()
            audioErrorStatus = null

            val opusFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 2)
            val opusHead = byteArrayOf(
                'O'.code.toByte(), 'p'.code.toByte(), 'u'.code.toByte(), 's'.code.toByte(),
                'H'.code.toByte(), 'e'.code.toByte(), 'a'.code.toByte(), 'd'.code.toByte(),
                1, // version
                2, // channels (stereo)
                0x38, 0x01, // pre-skip = 312 LE
                0x80.toByte(), 0xBB.toByte(), 0x00, 0x00, // 48000 Hz LE
                0x00, 0x00, // output gain
                0x00 // mapping family 0
            )
            val csd1 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(6_500_000L).array()
            val csd2 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(80_000_000L).array()
            opusFormat.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead))
            opusFormat.setByteBuffer("csd-1", ByteBuffer.wrap(csd1))
            opusFormat.setByteBuffer("csd-2", ByteBuffer.wrap(csd2))

            opusDecoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            opusDecoder.configure(opusFormat, null, null, 0)
            opusDecoder.start()

            while (running.get()) {
                val packet = ScreenStreamNativeBridge.pollAudioPacket()
                if (packet == null || packet.size <= 8) {
                    SystemClock.sleep(4L)
                    continue
                }
                val ptsUs = ByteBuffer.wrap(packet, 0, 8).order(ByteOrder.BIG_ENDIAN).long
                val payloadLen = packet.size - 8
                val inIdx = opusDecoder.dequeueInputBuffer(4_000L)
                if (inIdx >= 0) {
                    val inBuf = opusDecoder.getInputBuffer(inIdx)
                    if (inBuf != null && inBuf.capacity() >= payloadLen) {
                        inBuf.clear()
                        inBuf.put(packet, 8, payloadLen)
                        opusDecoder.queueInputBuffer(inIdx, 0, payloadLen, ptsUs, 0)
                    }
                }
                while (true) {
                    val outIdx = opusDecoder.dequeueOutputBuffer(bufInfo, 0L)
                    if (outIdx >= 0) {
                        val outBuf = opusDecoder.getOutputBuffer(outIdx)
                        if (outBuf != null && bufInfo.size > 0 && !audioMuted.get()) {
                            val pcm = ByteArray(bufInfo.size)
                            outBuf.position(bufInfo.offset)
                            outBuf.get(pcm, 0, bufInfo.size)
                            audioTrack.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
                        }
                        opusDecoder.releaseOutputBuffer(outIdx, false)
                    } else {
                        break
                    }
                }
            }
        } catch (err: Throwable) {
            audioErrorStatus = "Audio error: ${err.message ?: err.javaClass.simpleName}"
            Log.e("MyServer:ScreenStream", "Opus audio playback loop failed", err)
            mainHandler.post {
                if (running.get() && !audioMuted.get() && ::statusBanner.isInitialized) {
                    statusBanner.visibility = View.VISIBLE
                    statusBanner.text = audioErrorStatus ?: "Audio unavailable"
                }
            }
        } finally {
            releaseCodecQuietly(opusDecoder)
            try {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun releaseCodecQuietly(codec: MediaCodec?) {
        if (codec == null) return
        try {
            codec.stop()
        } catch (_: Throwable) {
        }
        try {
            codec.release()
        } catch (_: Throwable) {
        }
    }

    private fun enterImmersiveMode() {
        try {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } catch (_: Throwable) {
        }
    }

    private fun acquireWifiLock() {
        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                if (wm != null) {
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm.createWifiLock(mode, "MyServer:ScreenStream").apply {
                        setReferenceCounted(false)
                    }
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (_: Throwable) {
        }
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()
        acquireWifiLock()
    }

    override fun onPause() {
        super.onPause()
        cancelActiveTouchPointers()
        clearLocalTouchState()
        ScreenStreamNativeBridge.releaseAllInputs()
        releaseWifiLock()
    }

    override fun onStop() {
        super.onStop()
        cancelActiveTouchPointers()
        clearLocalTouchState()
        ScreenStreamNativeBridge.releaseAllInputs()
    }

    override fun onDestroy() {
        running.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        cancelActiveTouchPointers()
        clearLocalTouchState()
        ScreenStreamNativeBridge.releaseAllInputs()
        ScreenStreamNativeBridge.stopClient()
        releaseWifiLock()
        try {
            videoThread?.join(250L)
        } catch (_: Throwable) {
        }
        try {
            audioThread?.join(250L)
        } catch (_: Throwable) {
        }
        val listener = onClosedListener
        onClosedListener = null
        listener?.invoke(exitReason)
        super.onDestroy()
    }
}
