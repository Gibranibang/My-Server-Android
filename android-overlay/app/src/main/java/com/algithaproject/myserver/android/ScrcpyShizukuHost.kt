package com.algithaproject.myserver.android

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Turbo Mode Android Screen Host powered by Apache-2.0 `scrcpy-server` (v5.2)
 * launched through `PrivilegedBridge` (Shizuku 13.1.5 or Root `su`).
 *
 * Security:
 * - Extracts `assets/scrcpy-server` into private cache and strictly verifies its SHA-256
 *   checksum before launching via `app_process`.
 * - Forwards raw H.264 Annex-B video NALs and Opus audio directly into the exact same
 *   Rust `str0m` WebRTC host pipeline (`ScreenStreamHostBridge`).
 */
object ScrcpyShizukuHost {
    const val SCRCPY_VERSION = "5.2"
    const val SCRCPY_ASSET_NAME = "scrcpy-server"
    const val SCRCPY_SERVER_SHA256 = "24c077cb675b72adfa759e9d46a561585201a999fba172e196de85c71aae7e56"
    // Exact wire flags from Genymobile/scrcpy v5.2 Streamer.java
    private const val PACKET_FLAG_SESSION = 1L shl 63
    private const val PACKET_FLAG_CONFIG = 1L shl 62
    private const val PACKET_FLAG_KEY_FRAME = 1L shl 61
    private const val VIDEO_CODEC_ID_H264 = 0x68323634
    private const val AUDIO_CODEC_ID_OPUS = 0x6f707573
    private const val SC_CONTROL_MSG_TYPE_RESET_VIDEO = 17

    private val running = AtomicBoolean(false)
    private val secureRandom = SecureRandom()
    private var appContext: Context? = null
    private var serverProc: Process? = null
    private var videoSocket: LocalSocket? = null
    private var audioSocket: LocalSocket? = null
    private var controlSocket: LocalSocket? = null
    private var controlOut: DataOutputStream? = null
    private var readerThread: Thread? = null
    private var stdoutThread: Thread? = null
    private var audioThread: Thread? = null
    private var inputThread: Thread? = null

    @Volatile
    var onStateChanged: (() -> Unit)? = null

    @Volatile
    var activeMode: String = "none"
        private set

    @Volatile
    var activeScid: String = ""
        private set

    @Volatile
    var audioStatus: String = "idle"
        private set

    @Volatile
    var controlStatus: String = "idle"
        private set

    @Volatile
    var audioError: String = ""
        private set

    @Volatile
    var controlError: String = ""
        private set

    @Volatile
    var lastError: String = ""
        private set

    @Volatile
    private var lastStdoutLine: String = ""

    @Volatile
    var isPrivacyPaused: Boolean = false
        private set

    @Volatile
    private var lastResetVideoMs: Long = 0L

    @Volatile
    private var lastVideoFrameMs: Long = 0L

    @Volatile
    private var videoWidth: Int = 720

    @Volatile
    private var videoHeight: Int = 1280

    @Volatile
    private var curPointerX: Float = 0.5f

    @Volatile
    private var curPointerY: Float = 0.5f

    @Volatile
    private var pointerPressed: Boolean = false

    fun isTurboAvailable(): Boolean {
        return PrivilegedBridge.isShizukuAuthorized() || PrivilegedBridge.isRootAvailable()
    }

    fun isRunning(): Boolean = running.get()

    private fun generateScidHex(): String {
        val positive = secureRandom.nextInt() and 0x7FFFFFFF
        val nonZero = if (positive == 0) 1 else positive
        return String.format("%08x", nonZero)
    }

    fun setPrivacyPaused(paused: Boolean) {
        if (!running.get()) {
            isPrivacyPaused = false
            return
        }
        if (isPrivacyPaused != paused) {
            isPrivacyPaused = paused
            if (paused && pointerPressed) {
                pointerPressed = false
                val out = controlOut
                if (out != null) {
                    try {
                        writeTouchEvent(out, android.view.MotionEvent.ACTION_UP, curPointerX, curPointerY, 0, 0, 0)
                    } catch (_: Throwable) {
                    }
                }
            }
            appContext?.let { TurboScreenHostService.refresh(it) }
            try { onStateChanged?.invoke() } catch (_: Throwable) {}
        }
    }

    private fun extractAndVerifyServerJar(context: Context, execMode: String): String? {
        return try {
            val cacheFile = File(context.codeCacheDir, "scrcpy-server-v$SCRCPY_VERSION.jar")
            if (cacheFile.exists()) {
                try { cacheFile.setWritable(true, true) } catch (_: Throwable) {}
            }
            context.assets.open(SCRCPY_ASSET_NAME).use { input ->
                FileOutputStream(cacheFile).use { output ->
                    input.copyTo(output)
                }
            }
            val digest = MessageDigest.getInstance("SHA-256")
            cacheFile.inputStream().use { stream ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualHex.equals(SCRCPY_SERVER_SHA256, ignoreCase = true)) {
                cacheFile.delete()
                lastError = "scrcpy-server SHA-256 mismatch"
                return null
            }
            // Enforce Android 14+ ART W^X read-only permissions (0444) and copy to /data/local/tmp
            // so Shizuku (uid=2000) and Root can read it reliably without app-private denials.
            val tmpPath = "/data/local/tmp/myserver-scrcpy-server-v$SCRCPY_VERSION.jar"
            try {
                cacheFile.setReadable(true, false)
                cacheFile.setWritable(false, false)
            } catch (_: Throwable) {
            }
            val copiedOk = PrivilegedBridge.runShellCommand(
                execMode,
                "rm -f '$tmpPath' && cp '${cacheFile.absolutePath}' '$tmpPath' && chmod 0444 '$tmpPath'"
            )
            if (copiedOk) {
                val hashOut = PrivilegedBridge.runShellCommandOutput(execMode, "sha256sum '$tmpPath'") ?: ""
                if (hashOut.contains(SCRCPY_SERVER_SHA256, ignoreCase = true)) {
                    return tmpPath
                }
            }
            cacheFile.absolutePath
        } catch (t: Throwable) {
            lastError = "extract scrcpy-server failed: ${t.message ?: t.javaClass.simpleName}"
            null
        }
    }

    fun start(context: Context, hostConfigJson: String): Boolean {
        if (running.get()) return true
        val execMode = when {
            PrivilegedBridge.isShizukuAuthorized() -> PrivilegedBridge.MODE_SHIZUKU
            PrivilegedBridge.isRootAvailable() -> PrivilegedBridge.MODE_ROOT
            else -> return false
        }
        val serverPath = extractAndVerifyServerJar(context, execMode) ?: return false

        if (!ScreenStreamHostBridge.startHost(hostConfigJson)) {
            lastError = "Rust host engine failed to start"
            return false
        }
        lastError = ""
        lastStdoutLine = ""
        audioError = ""
        controlError = ""
        audioStatus = "connecting"
        controlStatus = "connecting"
        val sessionScid = generateScidHex()
        activeScid = sessionScid
        val socketName = "scrcpy_$sessionScid"
        appContext = context.applicationContext

        val cmd = buildString {
            append("CLASSPATH=").append(serverPath)
            append(" app_process / com.genymobile.scrcpy.Server ").append(SCRCPY_VERSION)
            append(" tunnel_forward=true")
            append(" audio=true")
            append(" audio_codec=opus")
            append(" video_codec=h264")
            append(" video_codec_options=i-frame-interval=1")
            append(" max_size=1280")
            append(" max_fps=60")
            append(" video_bit_rate=8000000")
            append(" control=true")
            append(" cleanup=true")
            append(" send_device_meta=false")
            append(" send_frame_meta=true")
            append(" send_dummy_byte=false")
            append(" scid=").append(sessionScid)
        }

        running.set(true)
        activeMode = execMode
        isPrivacyPaused = false
        lastResetVideoMs = 0L
        lastVideoFrameMs = 0L
        appContext?.let { TurboScreenHostService.start(it) }
        try { onStateChanged?.invoke() } catch (_: Throwable) {}

        val proc = PrivilegedBridge.spawnPrivilegedProcess(execMode, cmd)
        if (proc == null) {
            lastError = "Failed to spawn scrcpy-server via $execMode"
            running.set(false)
            activeMode = "none"
            activeScid = ""
            audioStatus = "idle"
            controlStatus = "idle"
            appContext?.let { TurboScreenHostService.stop(it) }
            appContext = null
            ScreenStreamHostBridge.stopHost()
            try { onStateChanged?.invoke() } catch (_: Throwable) {}
            return false
        }
        serverProc = proc

        stdoutThread = Thread({
            try {
                proc.inputStream.bufferedReader().use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            lastStdoutLine = trimmed.take(180)
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }, "MyServer-ScrcpyStdout").apply {
            isDaemon = true
            start()
        }

        Thread({
            try {
                val errOut = proc.errorStream.bufferedReader().readText().trim()
                val code = proc.waitFor()
                if (running.get()) {
                    lastError = if (errOut.isNotEmpty()) {
                        errOut.lineSequence().lastOrNull()?.take(180) ?: "scrcpy-server exited ($code)"
                    } else if (lastStdoutLine.isNotEmpty()) {
                        lastStdoutLine
                    } else {
                        "scrcpy-server exited ($code)"
                    }
                }
            } catch (t: Throwable) {
                if (running.get() && lastError.isEmpty()) {
                    lastError = "scrcpy-server error: ${t.message ?: t.javaClass.simpleName}"
                }
            } finally {
                if (running.get()) {
                    stop()
                }
            }
        }, "MyServer-ScrcpyProc").apply {
            isDaemon = true
            start()
        }

        readerThread = Thread({
            connectAndPumpVideo(socketName)
        }, "MyServer-ScrcpyStream").apply {
            isDaemon = true
            start()
        }

        return true
    }

    private fun connectAndPumpVideo(socketName: String) {
        var connected = false
        for (attempt in 0 until 40) {
            if (!running.get()) return
            try {
                val vs = LocalSocket()
                vs.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                videoSocket = vs
                connected = true
                break
            } catch (_: Throwable) {
                SystemClock.sleep(100L)
            }
        }
        if (!connected) {
            if (lastError.isEmpty()) lastError = "scrcpy-server LocalSocket timed out ($socketName)"
            stop()
            return
        }

        try {
            val vs = videoSocket ?: return
            // Connect all 3 tunnel_forward sockets in strict order BEFORE reading headers:
            // 1) videoSocket (already connected above)  2) audioSocket  3) controlSocket
            try {
                val asock = LocalSocket()
                asock.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                audioSocket = asock
                audioStatus = "connected"
                audioError = ""
                startAudioPump(asock)
            } catch (t: Throwable) {
                audioStatus = "error"
                audioError = "audio socket failed: ${t.message ?: t.javaClass.simpleName}".take(160)
                try { onStateChanged?.invoke() } catch (_: Throwable) {}
            }
            try {
                val cs = LocalSocket()
                cs.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                controlSocket = cs
                controlOut = DataOutputStream(cs.outputStream)
                controlStatus = "connected"
                controlError = ""
                startControlPump()
            } catch (t: Throwable) {
                controlStatus = "error"
                controlError = "control socket failed: ${t.message ?: t.javaClass.simpleName}".take(160)
                try { onStateChanged?.invoke() } catch (_: Throwable) {}
            }

            val dis = DataInputStream(vs.inputStream)
            // Read 4-byte video stream codec_id ("h264" = 0x68323634).
            // In scrcpy v5.2, Streamer.writeSessionMeta() follows immediately as a
            // 12-byte header packet ([PACKET_FLAG_SESSION | width][height]) with NO payload.
            val codecId = dis.readInt()
            if (codecId != VIDEO_CODEC_ID_H264) {
                lastError = "Unsupported scrcpy video codec: 0x${Integer.toHexString(codecId)}"
                return
            }

            while (running.get()) {
                val ptsAndFlags = dis.readLong()
                val sizeOrHeight = dis.readInt()
                if ((ptsAndFlags and PACKET_FLAG_SESSION) != 0L) {
                    val vw = (ptsAndFlags and 0xFFFFFFFFL).toInt()
                    val vh = sizeOrHeight
                    if (vw > 0 && vh > 0) {
                        videoWidth = vw
                        videoHeight = vh
                    }
                    continue
                }
                val packetLen = sizeOrHeight
                if (packetLen <= 0) continue
                if (packetLen > 4 * 1024 * 1024) {
                    lastError = "scrcpy video stream desync (len=$packetLen)"
                    break
                }
                val data = ByteArray(packetLen)
                dis.readFully(data)
                val isConfig = (ptsAndFlags and PACKET_FLAG_CONFIG) != 0L
                val isKey = (ptsAndFlags and PACKET_FLAG_KEY_FRAME) != 0L
                if (!isConfig) {
                    lastVideoFrameMs = SystemClock.elapsedRealtime()
                }
                if (!isPrivacyPaused || isConfig) {
                    ScreenStreamHostBridge.pushVideoFrame(data, isKey && !isConfig)
                }
            }
        } catch (t: Throwable) {
            if (running.get() && lastError.isEmpty()) {
                lastError = "video stream closed: ${t.message ?: t.javaClass.simpleName}"
            }
        } finally {
            if (running.get()) stop()
        }
    }

    private fun startAudioPump(sock: LocalSocket) {
        audioThread = Thread({
            try {
                val adis = DataInputStream(sock.inputStream)
                // Audio header: codec_id u32 ("opus" = 0x6f707573)
                val codecId = adis.readInt()
                if (codecId != AUDIO_CODEC_ID_OPUS) {
                    audioStatus = "error"
                    audioError = if (codecId == 0) {
                        "audio disabled by device or capture policy"
                    } else {
                        "unsupported scrcpy audio codec: 0x${Integer.toHexString(codecId)}"
                    }
                    try { onStateChanged?.invoke() } catch (_: Throwable) {}
                    return@Thread
                }
                while (running.get()) {
                    val ptsAndFlags = adis.readLong()
                    val len = adis.readInt()
                    if ((ptsAndFlags and PACKET_FLAG_SESSION) != 0L) continue
                    if (len <= 0) continue
                    if (len > 512 * 1024) {
                        audioStatus = "error"
                        audioError = "audio stream desync (len=$len)"
                        try { onStateChanged?.invoke() } catch (_: Throwable) {}
                        break
                    }
                    val data = ByteArray(len)
                    adis.readFully(data)
                    // Skip OpusHead / codec config packets (scrcpy v5.2: bit 62 = PACKET_FLAG_CONFIG)
                    val isConfig = (ptsAndFlags and PACKET_FLAG_CONFIG) != 0L
                    if (!isConfig && !isPrivacyPaused) {
                        ScreenStreamHostBridge.pushAudioPacket(data)
                    }
                }
            } catch (t: Throwable) {
                if (running.get() && audioError.isEmpty()) {
                    audioStatus = "closed"
                    audioError = "audio stream closed: ${t.message ?: t.javaClass.simpleName}".take(160)
                    try { onStateChanged?.invoke() } catch (_: Throwable) {}
                }
            }
        }, "MyServer-ScrcpyAudio").apply {
            isDaemon = true
            start()
        }
    }

    private fun writeTouchEvent(out: DataOutputStream, action: Int, xNorm: Float, yNorm: Float, pressure: Int, actionButton: Int, buttons: Int) {
        val w = videoWidth.coerceAtLeast(1)
        val h = videoHeight.coerceAtLeast(1)
        val x = (xNorm.coerceIn(0f, 1f) * (w - 1)).toInt().coerceIn(0, w - 1)
        val y = (yNorm.coerceIn(0f, 1f) * (h - 1)).toInt().coerceIn(0, h - 1)
        synchronized(out) {
            out.writeByte(2) // SC_CONTROL_MSG_TYPE_INJECT_TOUCH_EVENT
            out.writeByte(action)
            out.writeLong(0L) // pointerId
            out.writeInt(x)
            out.writeInt(y)
            out.writeShort(w)
            out.writeShort(h)
            out.writeShort(pressure)
            out.writeInt(actionButton)
            out.writeInt(buttons)
            out.flush()
        }
    }

    private fun writeScrollEvent(out: DataOutputStream, xNorm: Float, yNorm: Float, dx: Int, dy: Int) {
        val w = videoWidth.coerceAtLeast(1)
        val h = videoHeight.coerceAtLeast(1)
        val x = (xNorm.coerceIn(0f, 1f) * (w - 1)).toInt().coerceIn(0, w - 1)
        val y = (yNorm.coerceIn(0f, 1f) * (h - 1)).toInt().coerceIn(0, h - 1)
        // scrcpy ControlMessageReader multiplies i16FixedPointToFloat(short) by 16
        val hscroll = (dx.toFloat() / 120f / 16f).coerceIn(-1f, 1f)
        val vscroll = (dy.toFloat() / 120f / 16f).coerceIn(-1f, 1f)
        val hFixed = (hscroll * 32767f).toInt().coerceIn(-32768, 32767)
        val vFixed = (vscroll * 32767f).toInt().coerceIn(-32768, 32767)
        synchronized(out) {
            out.writeByte(3) // SC_CONTROL_MSG_TYPE_INJECT_SCROLL_EVENT
            out.writeInt(x)
            out.writeInt(y)
            out.writeShort(w)
            out.writeShort(h)
            out.writeShort(hFixed)
            out.writeShort(vFixed)
            out.writeInt(0) // buttons
            out.flush()
        }
    }

    private fun mapScancodeToAndroidKeyCode(scancode: Int, extended: Boolean): Int {
        if (extended) {
            return when (scancode) {
                0x48 -> android.view.KeyEvent.KEYCODE_DPAD_UP
                0x50 -> android.view.KeyEvent.KEYCODE_DPAD_DOWN
                0x4B -> android.view.KeyEvent.KEYCODE_DPAD_LEFT
                0x4D -> android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                0x47 -> android.view.KeyEvent.KEYCODE_MOVE_HOME
                0x4F -> android.view.KeyEvent.KEYCODE_MOVE_END
                0x49 -> android.view.KeyEvent.KEYCODE_PAGE_UP
                0x51 -> android.view.KeyEvent.KEYCODE_PAGE_DOWN
                0x52 -> android.view.KeyEvent.KEYCODE_INSERT
                0x53 -> android.view.KeyEvent.KEYCODE_FORWARD_DEL
                0x5B, 0x5C -> android.view.KeyEvent.KEYCODE_HOME
                0x1D -> android.view.KeyEvent.KEYCODE_CTRL_RIGHT
                0x38 -> android.view.KeyEvent.KEYCODE_ALT_RIGHT
                else -> -1
            }
        }
        return when (scancode) {
            0x01 -> android.view.KeyEvent.KEYCODE_ESCAPE
            0x02 -> android.view.KeyEvent.KEYCODE_1
            0x03 -> android.view.KeyEvent.KEYCODE_2
            0x04 -> android.view.KeyEvent.KEYCODE_3
            0x05 -> android.view.KeyEvent.KEYCODE_4
            0x06 -> android.view.KeyEvent.KEYCODE_5
            0x07 -> android.view.KeyEvent.KEYCODE_6
            0x08 -> android.view.KeyEvent.KEYCODE_7
            0x09 -> android.view.KeyEvent.KEYCODE_8
            0x0A -> android.view.KeyEvent.KEYCODE_9
            0x0B -> android.view.KeyEvent.KEYCODE_0
            0x0C -> android.view.KeyEvent.KEYCODE_MINUS
            0x0D -> android.view.KeyEvent.KEYCODE_EQUALS
            0x0E -> android.view.KeyEvent.KEYCODE_DEL
            0x0F -> android.view.KeyEvent.KEYCODE_TAB
            0x10 -> android.view.KeyEvent.KEYCODE_Q
            0x11 -> android.view.KeyEvent.KEYCODE_W
            0x12 -> android.view.KeyEvent.KEYCODE_E
            0x13 -> android.view.KeyEvent.KEYCODE_R
            0x14 -> android.view.KeyEvent.KEYCODE_T
            0x15 -> android.view.KeyEvent.KEYCODE_Y
            0x16 -> android.view.KeyEvent.KEYCODE_U
            0x17 -> android.view.KeyEvent.KEYCODE_I
            0x18 -> android.view.KeyEvent.KEYCODE_O
            0x19 -> android.view.KeyEvent.KEYCODE_P
            0x1A -> android.view.KeyEvent.KEYCODE_LEFT_BRACKET
            0x1B -> android.view.KeyEvent.KEYCODE_RIGHT_BRACKET
            0x1C -> android.view.KeyEvent.KEYCODE_ENTER
            0x1D -> android.view.KeyEvent.KEYCODE_CTRL_LEFT
            0x1E -> android.view.KeyEvent.KEYCODE_A
            0x1F -> android.view.KeyEvent.KEYCODE_S
            0x20 -> android.view.KeyEvent.KEYCODE_D
            0x21 -> android.view.KeyEvent.KEYCODE_F
            0x22 -> android.view.KeyEvent.KEYCODE_G
            0x23 -> android.view.KeyEvent.KEYCODE_H
            0x24 -> android.view.KeyEvent.KEYCODE_J
            0x25 -> android.view.KeyEvent.KEYCODE_K
            0x26 -> android.view.KeyEvent.KEYCODE_L
            0x27 -> android.view.KeyEvent.KEYCODE_SEMICOLON
            0x28 -> android.view.KeyEvent.KEYCODE_APOSTROPHE
            0x29 -> android.view.KeyEvent.KEYCODE_GRAVE
            0x2A -> android.view.KeyEvent.KEYCODE_SHIFT_LEFT
            0x2B -> android.view.KeyEvent.KEYCODE_BACKSLASH
            0x2C -> android.view.KeyEvent.KEYCODE_Z
            0x2D -> android.view.KeyEvent.KEYCODE_X
            0x2E -> android.view.KeyEvent.KEYCODE_C
            0x2F -> android.view.KeyEvent.KEYCODE_V
            0x30 -> android.view.KeyEvent.KEYCODE_B
            0x31 -> android.view.KeyEvent.KEYCODE_N
            0x32 -> android.view.KeyEvent.KEYCODE_M
            0x33 -> android.view.KeyEvent.KEYCODE_COMMA
            0x34 -> android.view.KeyEvent.KEYCODE_PERIOD
            0x35 -> android.view.KeyEvent.KEYCODE_SLASH
            0x36 -> android.view.KeyEvent.KEYCODE_SHIFT_RIGHT
            0x38 -> android.view.KeyEvent.KEYCODE_ALT_LEFT
            0x39 -> android.view.KeyEvent.KEYCODE_SPACE
            0x3A -> android.view.KeyEvent.KEYCODE_CAPS_LOCK
            else -> -1
        }
    }

    private fun startControlPump() {
        inputThread = Thread({
            while (running.get()) {
                val raw = ScreenStreamHostBridge.pollInputEventJson()
                if (raw.isNullOrBlank()) {
                    SystemClock.sleep(6L)
                    continue
                }
                try {
                    val out = controlOut ?: continue
                    val obj = org.json.JSONObject(raw)
                    when (obj.optString("kind")) {
                        "privacy_paused" -> {
                            isPrivacyPaused = obj.optBoolean("paused", false)
                            if (isPrivacyPaused && pointerPressed) {
                                pointerPressed = false
                                writeTouchEvent(out, android.view.MotionEvent.ACTION_UP, curPointerX, curPointerY, 0, 0, 0)
                            }
                            appContext?.let { TurboScreenHostService.refresh(it) }
                            try { onStateChanged?.invoke() } catch (_: Throwable) {}
                        }
                        "request_keyframe" -> {
                            val nowMs = SystemClock.elapsedRealtime()
                            if (nowMs - lastResetVideoMs >= 2500L && (lastVideoFrameMs == 0L || nowMs - lastVideoFrameMs >= 1500L)) {
                                lastResetVideoMs = nowMs
                                synchronized(out) {
                                    out.writeByte(SC_CONTROL_MSG_TYPE_RESET_VIDEO)
                                    out.flush()
                                }
                            }
                        }
                        "move_abs" -> {
                            curPointerX = obj.optDouble("x", 0.5).toFloat().coerceIn(0f, 1f)
                            curPointerY = obj.optDouble("y", 0.5).toFloat().coerceIn(0f, 1f)
                            if (pointerPressed) {
                                writeTouchEvent(out, android.view.MotionEvent.ACTION_MOVE, curPointerX, curPointerY, 0xFFFF, 0, android.view.MotionEvent.BUTTON_PRIMARY)
                            }
                        }
                        "mouse_btn" -> {
                            val pressed = obj.optBoolean("pressed", false)
                            val btn = obj.optInt("button", 0)
                            if (btn == 1 && !pressed) {
                                synchronized(out) {
                                    out.writeByte(0)
                                    out.writeByte(android.view.KeyEvent.ACTION_DOWN)
                                    out.writeInt(android.view.KeyEvent.KEYCODE_BACK)
                                    out.writeInt(0)
                                    out.writeInt(0)
                                    out.writeByte(0)
                                    out.writeByte(android.view.KeyEvent.ACTION_UP)
                                    out.writeInt(android.view.KeyEvent.KEYCODE_BACK)
                                    out.writeInt(0)
                                    out.writeInt(0)
                                    out.flush()
                                }
                            } else {
                                pointerPressed = pressed
                                val action = if (pressed) android.view.MotionEvent.ACTION_DOWN else android.view.MotionEvent.ACTION_UP
                                val pressure = if (pressed) 0xFFFF else 0
                                val buttons = if (pressed) android.view.MotionEvent.BUTTON_PRIMARY else 0
                                writeTouchEvent(out, action, curPointerX, curPointerY, pressure, android.view.MotionEvent.BUTTON_PRIMARY, buttons)
                            }
                        }
                        "touch_point" -> {
                            val tx = obj.optDouble("x", 0.5).toFloat().coerceIn(0f, 1f)
                            val ty = obj.optDouble("y", 0.5).toFloat().coerceIn(0f, 1f)
                            val tact = obj.optInt("action", 1)
                            val mAction = when (tact) {
                                0 -> android.view.MotionEvent.ACTION_DOWN
                                2 -> android.view.MotionEvent.ACTION_UP
                                3 -> android.view.MotionEvent.ACTION_CANCEL
                                else -> android.view.MotionEvent.ACTION_MOVE
                            }
                            val pressure = if (tact == 2 || tact == 3) 0 else 0xFFFF
                            writeTouchEvent(out, mAction, tx, ty, pressure, 0, if (pressure > 0) android.view.MotionEvent.BUTTON_PRIMARY else 0)
                        }
                        "scroll" -> {
                            val dx = obj.optInt("dx", 0)
                            val dy = obj.optInt("dy", 0)
                            writeScrollEvent(out, curPointerX, curPointerY, dx, dy)
                        }
                        "key_scancode" -> {
                            val sc = obj.optInt("scancode", 0)
                            val ext = obj.optBoolean("extended", false)
                            val pressed = obj.optBoolean("pressed", false)
                            val keyCode = mapScancodeToAndroidKeyCode(sc, ext)
                            if (keyCode > 0) {
                                synchronized(out) {
                                    out.writeByte(0) // SC_CONTROL_MSG_TYPE_INJECT_KEYCODE
                                    out.writeByte(if (pressed) android.view.KeyEvent.ACTION_DOWN else android.view.KeyEvent.ACTION_UP)
                                    out.writeInt(keyCode)
                                    out.writeInt(0)
                                    out.writeInt(0)
                                    out.flush()
                                }
                            }
                        }
                        "unicode_text" -> {
                            val text = obj.optString("text", "")
                            if (text.isNotEmpty()) {
                                val utf8 = text.toByteArray(Charsets.UTF_8)
                                if (utf8.size <= 300) {
                                    synchronized(out) {
                                        out.writeByte(1) // SC_CONTROL_MSG_TYPE_INJECT_TEXT
                                        out.writeInt(utf8.size)
                                        out.write(utf8)
                                        out.flush()
                                    }
                                }
                            }
                        }
                        "release_all" -> {
                            if (pointerPressed) {
                                pointerPressed = false
                                writeTouchEvent(out, android.view.MotionEvent.ACTION_UP, curPointerX, curPointerY, 0, 0, 0)
                            }
                        }
                        "android_nav" -> {
                            // Inject Android keycode via scrcpy control protocol (type 0 = INJECT_KEYCODE)
                            val keyCode = when (obj.optInt("action", 0)) {
                                0 -> android.view.KeyEvent.KEYCODE_BACK
                                1 -> android.view.KeyEvent.KEYCODE_HOME
                                2 -> android.view.KeyEvent.KEYCODE_APP_SWITCH
                                3 -> android.view.KeyEvent.KEYCODE_VOLUME_UP
                                4 -> android.view.KeyEvent.KEYCODE_VOLUME_DOWN
                                5 -> android.view.KeyEvent.KEYCODE_POWER
                                else -> -1
                            }
                            if (keyCode > 0) {
                                synchronized(out) {
                                    // ACTION_DOWN
                                    out.writeByte(0)
                                    out.writeByte(android.view.KeyEvent.ACTION_DOWN)
                                    out.writeInt(keyCode)
                                    out.writeInt(0)
                                    out.writeInt(0)
                                    // ACTION_UP
                                    out.writeByte(0)
                                    out.writeByte(android.view.KeyEvent.ACTION_UP)
                                    out.writeInt(keyCode)
                                    out.writeInt(0)
                                    out.writeInt(0)
                                    out.flush()
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }, "MyServer-ScrcpyInput").apply {
            isDaemon = true
            start()
        }
    }

    fun stop(fromService: Boolean = false) {
        if (!running.getAndSet(false)) return
        val ctx = appContext
        appContext = null
        activeMode = "none"
        activeScid = ""
        audioStatus = "idle"
        controlStatus = "idle"
        isPrivacyPaused = false
        pointerPressed = false
        try { serverProc?.destroyForcibly() } catch (_: Throwable) {}
        serverProc = null
        try { controlSocket?.close() } catch (_: Throwable) {}
        controlSocket = null
        controlOut = null
        try { audioSocket?.close() } catch (_: Throwable) {}
        audioSocket = null
        try { videoSocket?.close() } catch (_: Throwable) {}
        videoSocket = null
        ScreenStreamHostBridge.stopHost()
        if (!fromService && ctx != null) {
            TurboScreenHostService.stop(ctx)
        }
        try { onStateChanged?.invoke() } catch (_: Throwable) {}
        try {
            readerThread?.join(200L)
            stdoutThread?.join(150L)
            audioThread?.join(200L)
            inputThread?.join(200L)
        } catch (_: Throwable) {
        }
        readerThread = null
        stdoutThread = null
        audioThread = null
        inputThread = null
    }
}
