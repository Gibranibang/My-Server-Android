package com.algithaproject.myserver.android

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * JNI bridge for secondary/virtual Android host streams (`screen-viewer-*`).
 * Kept separate from `ScreenStreamHostBridge` so the existing 8-method `"main"`
 * JNI contract stays 100% backward-compatible.
 */
object ScreenStreamMultiHostBridge {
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
    external fun nativeStartHostStream(streamId: String, configJson: String): Boolean

    @JvmStatic
    external fun nativeStopHostStream(streamId: String)

    @JvmStatic
    external fun nativePushStreamVideoFrame(streamId: String, data: ByteArray, isKeyframe: Boolean)

    @JvmStatic
    external fun nativePushStreamAudioPacket(streamId: String, data: ByteArray)

    @JvmStatic
    external fun nativePollStreamInputEvent(streamId: String): String?

    @JvmStatic
    external fun nativeSetStreamPrivacyPaused(streamId: String, paused: Boolean)

    @JvmStatic
    external fun nativeGetAllHostStreamsJson(): String

    @JvmStatic
    external fun nativeStopAllHostStreams()

    @JvmStatic
    external fun nativePollHostSignalEvent(): String?

    @JvmStatic
    external fun nativeSendHostSignalJson(json: String): Boolean

    fun startHostStream(streamId: String, configJson: String): Boolean {
        if (!ensureLoaded()) return false
        return try {
            nativeStartHostStream(streamId, configJson)
        } catch (_: Throwable) {
            false
        }
    }

    fun stopHostStream(streamId: String) {
        if (!ensureLoaded()) return
        try {
            nativeStopHostStream(streamId)
        } catch (_: Throwable) {
        }
    }

    fun pushStreamVideoFrame(streamId: String, data: ByteArray, isKeyframe: Boolean) {
        if (!ensureLoaded()) return
        try {
            nativePushStreamVideoFrame(streamId, data, isKeyframe)
        } catch (_: Throwable) {
        }
    }

    fun pushStreamAudioPacket(streamId: String, data: ByteArray) {
        if (!ensureLoaded()) return
        try {
            nativePushStreamAudioPacket(streamId, data)
        } catch (_: Throwable) {
        }
    }

    fun pollStreamInputEvent(streamId: String): String? {
        if (!ensureLoaded()) return null
        return try {
            nativePollStreamInputEvent(streamId)
        } catch (_: Throwable) {
            null
        }
    }

    fun setStreamPrivacyPaused(streamId: String, paused: Boolean) {
        if (!ensureLoaded()) return
        try {
            nativeSetStreamPrivacyPaused(streamId, paused)
        } catch (_: Throwable) {
        }
    }

    fun getAllHostStreamsJson(): String {
        if (!ensureLoaded()) return "[]"
        return try {
            nativeGetAllHostStreamsJson()
        } catch (_: Throwable) {
            "[]"
        }
    }

    fun stopAllHostStreams() {
        if (!ensureLoaded()) return
        try {
            nativeStopAllHostStreams()
        } catch (_: Throwable) {
        }
    }

    fun pollHostSignalEvent(): String? {
        if (!ensureLoaded()) return null
        return try {
            nativePollHostSignalEvent()
        } catch (_: Throwable) {
            null
        }
    }

    fun sendHostSignalJson(json: String): Boolean {
        if (!ensureLoaded()) return false
        return try {
            nativeSendHostSignalJson(json)
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Launch specification for a single `scrcpy-server` stream instance (`main` or `virtual`).
 */
data class StreamLaunchSpec(
    val streamId: String = ScrcpySessionManager.MAIN_STREAM_ID,
    val displayMode: String = "main", // "main" | "virtual"
    val appPackage: String? = null,
    val appLabel: String? = null,
    val requestClientId: String? = null,
    val width: Int = 720,
    val height: Int = 1280,
    val dpi: Int = 320,
    val audioEnabled: Boolean = (displayMode != "virtual"),
    val forceStop: Boolean = true,
    val systemDecorations: Boolean = false,
    val desktopMode: Boolean = false,
    val imePolicy: String = "hide",
    val vdName: String = "MyServerApp",
    val skipUhidRetry: Boolean = false
)

/**
 * Single isolated Turbo Mode `scrcpy-server v5.2` stream instance.
 * Each instance owns its own random 31-bit `scid`, sockets, threads, and UHID/metaState keyboard state.
 */
class ScrcpyHostInstance(
    val streamId: String,
    val spec: StreamLaunchSpec,
    private val onTerminated: (String, ScrcpyHostInstance) -> Unit,
    private val onChange: () -> Unit,
    private val onStartupFailure: ((StreamLaunchSpec, String) -> Unit)? = null
) {
    private val isMain: Boolean = streamId == ScrcpySessionManager.MAIN_STREAM_ID
    private val serverSwapLock = Any()
    @Volatile
    private var currentServerAudio: Boolean = false
    @Volatile
    private var audioDisabledAfterCrash: Boolean = false
    @Volatile
    private var audioFallbackPending: Boolean = false
    @Volatile
    private var currentServerPath: String = ""
    private val running = AtomicBoolean(false)
    private val instanceRunId = AtomicLong(0L)
    private val startupFailureReported = AtomicBoolean(false)
    private val appLaunched = AtomicBoolean(false)
    private var appContext: Context? = null
    private var serverProc: Process? = null
    private var videoSocket: LocalSocket? = null
    private var audioSocket: LocalSocket? = null
    private var controlSocket: LocalSocket? = null
    private var controlOut: DataOutputStream? = null
    private var readerThread: Thread? = null
    private var stdoutThread: Thread? = null
    private var audioThread: Thread? = null
    private var controlInThread: Thread? = null
    private var inputThread: Thread? = null

    @Volatile
    var activeMode: String = "none"
        private set

    @Volatile
    var activeScid: String = ""
        private set

    @Volatile
    var keyboardMode: String = "idle"
        private set

    @Volatile
    private var uhidKeyboardActive: Boolean = false

    private val keyboardLock = Any()
    private var uhidMods: Int = 0
    private val uhidKeys: MutableList<Int> = ArrayList(6)
    private var metaCtrlLeft: Boolean = false
    private var metaCtrlRight: Boolean = false
    private var metaShiftLeft: Boolean = false
    private var metaShiftRight: Boolean = false
    private var metaAltLeft: Boolean = false
    private var metaAltRight: Boolean = false
    private var metaMetaLeft: Boolean = false
    private var metaMetaRight: Boolean = false
    private var metaCapsLock: Boolean = false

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
    var lastStopReason: String = ""
        private set

    @Volatile
    var uhidDisabledByCrash: Boolean = false

    @Volatile
    private var lastStdoutLine: String = ""

    @Volatile
    private var lastStdoutErrorLine: String = ""

    @Volatile
    private var uhidSentForSession: Boolean = false

    @Volatile
    private var softImeSuppressedForSession: Boolean = false

    @Volatile
    private var softImeExecMode: String = "none"

    @Volatile
    internal var shouldRetryWithoutUhid: Boolean = false
        private set

    @Volatile
    var isPhysicalScreenOff: Boolean = false
        private set

    @Volatile
    var procExitCode: Int? = null
        private set

    @Volatile
    var procStderrSummary: String = ""
        private set

    @Volatile
    private var procDoneLatch: CountDownLatch = CountDownLatch(1)

    @Volatile
    var isPrivacyPaused: Boolean = false
        private set

    @Volatile
    private var lastResetVideoMs: Long = 0L

    @Volatile
    private var lastResizeDisplayMs: Long = 0L

    @Volatile
    private var lastRequestedResizeW: Int = 0

    @Volatile
    private var lastRequestedResizeH: Int = 0

    @Volatile
    private var lastVideoFrameMs: Long = 0L

    @Volatile
    private var videoWidth: Int = spec.width.coerceAtLeast(320)

    @Volatile
    private var videoHeight: Int = spec.height.coerceAtLeast(320)

    @Volatile
    private var curPointerX: Float = 0.5f

    @Volatile
    private var curPointerY: Float = 0.5f

    @Volatile
    private var pointerPressed: Boolean = false

    fun isRunning(): Boolean = running.get()

    private fun startRustHost(configJson: String): Boolean {
        return if (isMain) {
            ScreenStreamHostBridge.startHost(configJson)
        } else {
            ScreenStreamMultiHostBridge.startHostStream(streamId, configJson)
        }
    }

    private fun stopRustHost() {
        if (isMain) {
            ScreenStreamHostBridge.stopHost()
        } else {
            ScreenStreamMultiHostBridge.stopHostStream(streamId)
        }
    }

    private fun pushVideoFrame(data: ByteArray, isKey: Boolean) {
        if (isMain) {
            ScreenStreamHostBridge.pushVideoFrame(data, isKey)
        } else {
            ScreenStreamMultiHostBridge.pushStreamVideoFrame(streamId, data, isKey)
        }
    }

    private fun pushAudioPacket(data: ByteArray) {
        if (isMain) {
            ScreenStreamHostBridge.pushAudioPacket(data)
        } else {
            ScreenStreamMultiHostBridge.pushStreamAudioPacket(streamId, data)
        }
    }

    private fun pollInputEventJson(): String? {
        return if (isMain) {
            ScreenStreamHostBridge.pollInputEventJson()
        } else {
            ScreenStreamMultiHostBridge.pollStreamInputEvent(streamId)
        }
    }

    private fun resetKeyboardState() {
        synchronized(keyboardLock) {
            uhidMods = 0
            uhidKeys.clear()
            metaCtrlLeft = false
            metaCtrlRight = false
            metaShiftLeft = false
            metaShiftRight = false
            metaAltLeft = false
            metaAltRight = false
            metaMetaLeft = false
            metaMetaRight = false
        }
    }

    private fun buildAndroidMetaState(): Int {
        synchronized(keyboardLock) {
            var meta = 0
            if (metaCtrlLeft) meta = meta or android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_CTRL_LEFT_ON
            if (metaCtrlRight) meta = meta or android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_CTRL_RIGHT_ON
            if (metaShiftLeft) meta = meta or android.view.KeyEvent.META_SHIFT_ON or android.view.KeyEvent.META_SHIFT_LEFT_ON
            if (metaShiftRight) meta = meta or android.view.KeyEvent.META_SHIFT_ON or android.view.KeyEvent.META_SHIFT_RIGHT_ON
            if (metaAltLeft) meta = meta or android.view.KeyEvent.META_ALT_ON or android.view.KeyEvent.META_ALT_LEFT_ON
            if (metaAltRight) meta = meta or android.view.KeyEvent.META_ALT_ON or android.view.KeyEvent.META_ALT_RIGHT_ON
            if (metaMetaLeft) meta = meta or android.view.KeyEvent.META_META_ON or android.view.KeyEvent.META_META_LEFT_ON
            if (metaMetaRight) meta = meta or android.view.KeyEvent.META_META_ON or android.view.KeyEvent.META_META_RIGHT_ON
            if (metaCapsLock) meta = meta or android.view.KeyEvent.META_CAPS_LOCK_ON
            return meta
        }
    }

    private fun writeUhidCreateKeyboard(out: DataOutputStream) {
        val label = if (isMain) "My-Server Keyboard" else "My-Server App Keyboard"
        val nameBytes = label.toByteArray(Charsets.UTF_8)
        synchronized(out) {
            out.writeByte(ScrcpySessionManager.SC_CONTROL_MSG_TYPE_UHID_CREATE)
            out.writeShort(ScrcpySessionManager.UHID_KEYBOARD_ID)
            out.writeShort(0) // vendorId
            out.writeShort(0) // productId
            out.writeByte(nameBytes.size)
            out.write(nameBytes)
            out.writeShort(ScrcpySessionManager.HID_KEYBOARD_REPORT_DESC.size)
            out.write(ScrcpySessionManager.HID_KEYBOARD_REPORT_DESC)
            out.flush()
        }
    }

    private fun writeUhidKeyboardReport(out: DataOutputStream, snapshot: ByteArray? = null) {
        val report = snapshot ?: ByteArray(8).also { buf ->
            synchronized(keyboardLock) {
                buf[0] = (uhidMods and 0xFF).toByte()
                buf[1] = 0
                for (i in 0 until minOf(6, uhidKeys.size)) {
                    buf[2 + i] = (uhidKeys[i] and 0xFF).toByte()
                }
            }
        }
        synchronized(out) {
            out.writeByte(ScrcpySessionManager.SC_CONTROL_MSG_TYPE_UHID_INPUT)
            out.writeShort(ScrcpySessionManager.UHID_KEYBOARD_ID)
            out.writeShort(report.size)
            out.write(report)
            out.flush()
        }
    }

    private fun writeUhidDestroyKeyboard(out: DataOutputStream) {
        synchronized(out) {
            out.writeByte(ScrcpySessionManager.SC_CONTROL_MSG_TYPE_UHID_DESTROY)
            out.writeShort(ScrcpySessionManager.UHID_KEYBOARD_ID)
            out.flush()
        }
    }

    private fun writeStartApp(out: DataOutputStream, appPackage: String, forceStop: Boolean) {
        val cleanPkg = appPackage.trim()
        if (cleanPkg.isEmpty() || !AndroidAppCatalog.isValidPackageName(cleanPkg)) return
        val nameStr = if (forceStop) "+$cleanPkg" else cleanPkg
        val bytes = nameStr.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > 255) return
        synchronized(out) {
            out.writeByte(ScrcpySessionManager.SC_CONTROL_MSG_TYPE_START_APP)
            out.writeByte(bytes.size) // parseString(1): 1-byte length prefix
            out.write(bytes)
            out.flush()
        }
    }

    private fun writeResizeDisplay(out: DataOutputStream, width: Int, height: Int) {
        // CRITICAL: scrcpy v5.2 Controller.java:880 casts (NewDisplayCapture) surfaceCapture
        // with NO instanceof guard — never send TYPE_RESIZE_DISPLAY to main display!
        if (isMain || !spec.displayMode.equals("virtual", ignoreCase = true)) return
        val safeW = (width.coerceIn(320, 1920) and 0xFFFE)
        val safeH = (height.coerceIn(320, 1920) and 0xFFFE)
        synchronized(out) {
            out.writeByte(ScrcpySessionManager.SC_CONTROL_MSG_TYPE_RESIZE_DISPLAY)
            out.writeShort(safeW)
            out.writeShort(safeH)
            out.flush()
        }
    }

    private fun maybeMarkUhidFailureAndRetry(errText: String) {
        if (!uhidSentForSession) return
        val isNativeCrash = errText.contains("Aborted", ignoreCase = true) ||
            errText.contains("SIGABRT", ignoreCase = true) ||
            errText.contains("FATAL", ignoreCase = true) ||
            errText.contains("Check failed", ignoreCase = true)
        val explicitUhidErr = errText.contains("Controller error", ignoreCase = true) ||
            errText.contains("EACCES", ignoreCase = true) ||
            errText.contains("uhid", ignoreCase = true) ||
            errText.contains("InputManager", ignoreCase = true) ||
            errText.contains("ErrnoException", ignoreCase = true)
        if (!explicitUhidErr || isNativeCrash) {
            ScrcpySessionManager.appendLog(
                "uhid:$streamId",
                "skip-disable mode=$activeMode isNativeCrash=$isNativeCrash explicitUhid=$explicitUhidErr err=${errText.take(180)}"
            )
            return
        }
        val ctx = appContext ?: ScrcpySessionManager.getSavedAppContext()
        ScrcpySessionManager.lastUhidError = errText.ifBlank { "UHID controller error on $activeMode" }.take(180)
        ScrcpySessionManager.appendLog("uhid:$streamId", "disable mode=$activeMode err=${ScrcpySessionManager.lastUhidError}")
        ScrcpySessionManager.markUhidDisabledForDevice(ctx, activeMode)
        if (isMain && lastVideoFrameMs == 0L && !spec.skipUhidRetry) {
            shouldRetryWithoutUhid = true
        }
    }

    private fun writeSetDisplayPower(out: DataOutputStream, on: Boolean) {
        synchronized(out) {
            out.writeByte(ScrcpySessionManager.SC_CONTROL_MSG_TYPE_SET_DISPLAY_POWER)
            out.writeByte(if (on) 1 else 0)
            out.flush()
        }
    }

    private fun releaseAllInputs(out: DataOutputStream) {
        if (pointerPressed) {
            pointerPressed = false
            writeTouchEvent(out, android.view.MotionEvent.ACTION_UP, curPointerX, curPointerY, 0, 0, 0)
        }
        val hadKeys = synchronized(keyboardLock) {
            val active = uhidMods != 0 || uhidKeys.isNotEmpty()
            uhidMods = 0
            uhidKeys.clear()
            metaCtrlLeft = false
            metaCtrlRight = false
            metaShiftLeft = false
            metaShiftRight = false
            metaAltLeft = false
            metaAltRight = false
            metaMetaLeft = false
            metaMetaRight = false
            active
        }
        if (uhidKeyboardActive && hadKeys) {
            writeUhidKeyboardReport(out, ByteArray(8))
        }
    }

    fun setPrivacyPaused(paused: Boolean) {
        if (!running.get()) {
            isPrivacyPaused = false
            return
        }
        if (isPrivacyPaused != paused) {
            isPrivacyPaused = paused
            if (paused) {
                val out = controlOut
                if (out != null) {
                    try {
                        releaseAllInputs(out)
                    } catch (_: Throwable) {
                    }
                }
            }
            try { onChange() } catch (_: Throwable) {}
        }
    }

    fun start(context: Context, execMode: String, serverPath: String, hostConfigJson: String): Boolean {
        synchronized(serverSwapLock) {
            if (running.get()) return true
            if (!startRustHost(hostConfigJson)) {
                lastError = "Rust host engine failed to start ($streamId)"
                return false
            }
            appContext = context.applicationContext
            audioDisabledAfterCrash = false
            audioFallbackPending = false
            // Main starts with audio=false when zero viewers are connected so the phone
            // speaker stays free during idle / Always-On; swaps to audio=true once a viewer
            // connects (using the exact proven scrcpy-server command).
            val initialAudio = if (isMain) ScrcpySessionManager.isAudioDemandActive() else spec.audioEnabled
            val ok = launchServerProcessLocked(
                context = context,
                execMode = execMode,
                serverPath = serverPath,
                withAudio = initialAudio,
                resetRuntimeFlags = true
            )
            if (!ok) {
                stopRustHost()
                appContext = null
                try { onChange() } catch (_: Throwable) {}
            }
            return ok
        }
    }

    fun setServerAudioEnabled(withAudio: Boolean): Boolean {
        if (!isMain) return false
        synchronized(serverSwapLock) {
            if (!running.get()) return false
            if (withAudio && audioDisabledAfterCrash) {
                ScrcpySessionManager.appendLog("audio:$streamId", "skip audio=true (disabled after prior crash this run)")
                return false
            }
            if (currentServerAudio == withAudio) return true
            ScrcpySessionManager.appendLog("audio:$streamId", "swap audio=$withAudio mode=$activeMode oldScid=$activeScid")
            val ctx = appContext ?: ScrcpySessionManager.getSavedAppContext() ?: return false
            val execMode = activeMode
            val jarPath = currentServerPath
            if (jarPath.isBlank() || (execMode != PrivilegedBridge.MODE_SHIZUKU && execMode != PrivilegedBridge.MODE_ROOT)) {
                return false
            }

            // Bump runId FIRST so old proc/video/audio/control threads never trigger stop()
            // or mark UHID as broken during the intentional in-place audio toggle.
            instanceRunId.incrementAndGet()
            val oldProc = serverProc
            val oldScid = activeScid
            val oldControlOut = controlOut
            val oldControlSock = controlSocket
            val oldAudioSock = audioSocket
            val oldVideoSock = videoSocket
            val oldReader = readerThread
            val oldStdout = stdoutThread
            val oldAudio = audioThread
            val oldCtlIn = controlInThread
            val oldInput = inputThread

            serverProc = null
            controlOut = null
            controlSocket = null
            audioSocket = null
            videoSocket = null
            readerThread = null
            stdoutThread = null
            audioThread = null
            controlInThread = null
            inputThread = null

            if (uhidKeyboardActive && oldControlOut != null) {
                uhidKeyboardActive = false
                try {
                    resetKeyboardState()
                    writeUhidKeyboardReport(oldControlOut, ByteArray(8))
                    writeUhidDestroyKeyboard(oldControlOut)
                } catch (_: Throwable) {
                }
            } else {
                uhidKeyboardActive = false
                resetKeyboardState()
            }
            pointerPressed = false
            try { oldControlSock?.close() } catch (_: Throwable) {}
            try { oldAudioSock?.close() } catch (_: Throwable) {}
            try { oldVideoSock?.close() } catch (_: Throwable) {}
            // Graceful stop before respawn so AudioFlinger / binder / app_process64 release cleanly.
            if (oldScid.isNotEmpty()) {
                try {
                    PrivilegedBridge.runShellCommand(execMode, "pkill -TERM -f '[s]cid=$oldScid' || true")
                } catch (_: Throwable) {
                }
            }
            val exited = if (oldProc != null) {
                try { oldProc.waitFor(700L, TimeUnit.MILLISECONDS) } catch (_: Throwable) { false }
            } else {
                true
            }
            if (!exited) {
                try { oldProc?.destroyForcibly() } catch (_: Throwable) {}
                if (oldScid.isNotEmpty()) {
                    try {
                        PrivilegedBridge.runShellCommand(execMode, "pkill -KILL -f '[s]cid=$oldScid' || true")
                    } catch (_: Throwable) {
                    }
                }
            }
            SystemClock.sleep(250L)
            try {
                oldReader?.join(150L)
                oldStdout?.join(100L)
                oldAudio?.join(150L)
                oldCtlIn?.join(100L)
                oldInput?.join(150L)
            } catch (_: Throwable) {
            }

            // Ensure staged scrcpy-server jar still exists and is readable before spawning a new app_process.
            val verifiedJar = ScrcpySessionManager.ensureServerJarPresent(ctx, execMode, jarPath) ?: jarPath
            currentServerPath = verifiedJar

            val ok = launchServerProcessLocked(
                context = ctx,
                execMode = execMode,
                serverPath = verifiedJar,
                withAudio = withAudio,
                resetRuntimeFlags = false
            )
            if (!ok) {
                running.set(false)
                activeMode = "none"
                activeScid = ""
                audioStatus = "error"
                controlStatus = "idle"
                currentServerAudio = false
                stopRustHost()
                appContext = null
                onTerminated(streamId, this)
                try { onChange() } catch (_: Throwable) {}
            }
            return ok
        }
    }

    private fun launchServerProcessLocked(
        context: Context,
        execMode: String,
        serverPath: String,
        withAudio: Boolean,
        resetRuntimeFlags: Boolean
    ): Boolean {
        audioFallbackPending = false
        lastError = ""
        if (resetRuntimeFlags) {
            lastStopReason = ""
            isPrivacyPaused = false
            isPhysicalScreenOff = false
            shouldRetryWithoutUhid = false
        }
        lastStdoutLine = ""
        lastStdoutErrorLine = ""
        procExitCode = null
        procStderrSummary = ""
        uhidSentForSession = false
        procDoneLatch = CountDownLatch(1)
        audioError = ""
        controlError = ""
        audioStatus = if (isMain && !withAudio) "standby" else if (withAudio) "connecting" else "disabled"
        controlStatus = "connecting"
        keyboardMode = "idle"
        uhidKeyboardActive = false
        metaCapsLock = false
        resetKeyboardState()

        val sessionScid = ScrcpySessionManager.generateScidHex()
        activeScid = sessionScid
        val effectiveServerPath = ScrcpySessionManager.stageUniqueServerJar(context, execMode, sessionScid)
        if (effectiveServerPath.isNullOrBlank()) {
            lastError = ScrcpySessionManager.lastError.ifEmpty { "Failed to stage scrcpy-server jar for $sessionScid" }
            ScrcpySessionManager.appendLog("jar:$streamId", lastError)
            return false
        }
        currentServerAudio = withAudio
        currentServerPath = effectiveServerPath
        val socketName = "scrcpy_$sessionScid"
        val uhidLockedForMode = ScrcpySessionManager.isUhidDisabledForDevice(context, execMode)
        var rootUhidGid: Int? = null
        var rootSuppGroups: List<Int> = emptyList()
        var rootUhidReason = ""
        val probeNodeOk = if (!spec.skipUhidRetry && !uhidLockedForMode) {
            if (execMode == PrivilegedBridge.MODE_ROOT) {
                // Avoid false-positive `exec 3<>/dev/uhid` as uid=0: scrcpy-server calls Os.setuid(2000)
                // on startup, so root keeps /dev/uhid access only when launched with supplementary group `uhid`
                // while preserving standard Android groups (shell/audio/input/log/inet/graphics/readproc).
                val gid = PrivilegedBridge.resolveUhidGid(execMode)
                val resolvedGroups = if (gid != null) PrivilegedBridge.resolveRootSuppGroups(gid) else emptyList()
                when {
                    gid == null -> {
                        rootUhidReason = "Could not resolve /dev/uhid group GID on root"
                        false
                    }
                    resolvedGroups.isEmpty() -> {
                        rootUhidReason = "su does not support -G $gid (uhid supplementary group)"
                        false
                    }
                    !PrivilegedBridge.runShellCommand(execMode, "test -c /dev/uhid && exec 3<>/dev/uhid") -> {
                        rootUhidReason = "/dev/uhid unavailable or denied on root"
                        false
                    }
                    else -> {
                        rootUhidGid = gid
                        rootSuppGroups = resolvedGroups
                        true
                    }
                }
            } else {
                PrivilegedBridge.runShellCommand(execMode, "test -c /dev/uhid && exec 3<>/dev/uhid")
            }
        } else {
            false
        }
        val probeUhid = !spec.skipUhidRetry && !uhidLockedForMode && probeNodeOk
        if (probeUhid) {
            ScrcpySessionManager.lastUhidError = ""
        } else if (!spec.skipUhidRetry && !uhidLockedForMode && !probeNodeOk) {
            ScrcpySessionManager.lastUhidError = rootUhidReason.ifEmpty { "/dev/uhid unavailable or denied on $execMode" }
        }
        ScrcpySessionManager.appendLog(
            "launch:$streamId",
            "mode=$execMode display=${spec.displayMode} audio=$withAudio scid=$sessionScid uhidLocked=$uhidLockedForMode probeUhid=$probeUhid suppGid=$rootUhidGid suppGroups=${rootSuppGroups.joinToString(",")} uhidErr=${ScrcpySessionManager.lastUhidError}"
        )

        val isVirtual = spec.displayMode.equals("virtual", ignoreCase = true)
        val safeW = (spec.width.coerceIn(320, 1920) and 0xFFFE)
        val safeH = (spec.height.coerceIn(320, 1920) and 0xFFFE)
        val safeDpi = spec.dpi.coerceIn(120, 640)
        val safeVdName = spec.vdName.replace(Regex("[^A-Za-z0-9_-]"), "").take(24).ifEmpty { "MyServerApp" }
        val safeIme = when (spec.imePolicy.lowercase()) {
            "hide", "fallback_display", "local" -> spec.imePolicy.lowercase()
            else -> "local"
        }

        val cmd = buildString {
            append("CLASSPATH=").append(effectiveServerPath)
            append(" app_process / com.genymobile.scrcpy.Server ").append(ScrcpyShizukuHost.SCRCPY_VERSION)
            append(" tunnel_forward=true")
            append(" audio=").append(if (withAudio) "true" else "false")
            if (withAudio) {
                append(" audio_codec=opus")
            }
            append(" video_codec=h264")
            append(" video_codec_options=i-frame-interval=2,repeat-previous-frame-after:long=100000")
            append(" max_size=1280")
            append(" max_fps=60")
            append(" video_bit_rate=10000000")
            append(" control=true")
            append(" cleanup=true")
            append(" stay_awake=true")
            append(" send_device_meta=false")
            append(" send_frame_meta=true")
            append(" send_dummy_byte=false")
            if (isVirtual) {
                append(" new_display=").append(safeW).append('x').append(safeH).append('/').append(safeDpi)
                append(" vd_destroy_content=true")
                append(" vd_system_decorations=").append(if (spec.systemDecorations) "true" else "false")
                append(" vd_desktop_mode=").append(if (spec.desktopMode) "true" else "false")
                append(" vd_name=").append(safeVdName)
                append(" flex_display=true")
                append(" display_ime_policy=").append(safeIme)
            }
            append(" scid=").append(sessionScid)
        }

        val myRunId = instanceRunId.incrementAndGet()
        running.set(true)
        activeMode = execMode
        lastResetVideoMs = 0L
        lastResizeDisplayMs = 0L
        lastRequestedResizeW = 0
        lastRequestedResizeH = 0
        lastVideoFrameMs = 0L
        try { onChange() } catch (_: Throwable) {}

        val suppGidArg = if (probeUhid && execMode == PrivilegedBridge.MODE_ROOT) rootUhidGid else null
        val suppGroupsArg = if (probeUhid && execMode == PrivilegedBridge.MODE_ROOT) rootSuppGroups else null
        ScrcpySessionManager.appendLog("cmd:$streamId", "suppGid=$suppGidArg suppGroups=${suppGroupsArg?.joinToString(",") ?: ""} $cmd")
        val proc = PrivilegedBridge.spawnPrivilegedProcess(
            execMode,
            cmd,
            suppGroupGid = suppGidArg,
            suppGroupGids = suppGroupsArg
        )
        if (proc == null) {
            try { PrivilegedBridge.runShellCommand(execMode, "rm -f '$effectiveServerPath'") } catch (_: Throwable) {}
            lastError = "Failed to spawn scrcpy-server via $execMode ($streamId)"
            ScrcpySessionManager.appendLog("launch:$streamId", lastError)
            running.set(false)
            activeMode = "none"
            activeScid = ""
            currentServerAudio = false
            audioStatus = "idle"
            controlStatus = "idle"
            return false
        }
        serverProc = proc

        stdoutThread = Thread({
            try {
                proc.inputStream.bufferedReader().use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty() && instanceRunId.get() == myRunId) {
                            lastStdoutLine = trimmed.take(180)
                            ScrcpySessionManager.appendLog("out:$streamId", trimmed.take(260))
                            if (trimmed.contains("ERROR") || trimmed.contains("Exception") ||
                                trimmed.contains("Failed") || trimmed.contains("Permission") || trimmed.contains("denied")
                            ) {
                                lastStdoutErrorLine = trimmed.take(180)
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }, "MyServer-ScrcpyOut-$streamId").apply {
            isDaemon = true
            start()
        }

        val myLatch = procDoneLatch
        Thread({
            var skippingStopForFallback = false
            try {
                val errOut = proc.errorStream.bufferedReader().readText().trim()
                val code = proc.waitFor()
                if (instanceRunId.get() == myRunId) {
                    procExitCode = code
                    if (errOut.isNotEmpty()) {
                        errOut.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList().takeLast(20).forEach { ln ->
                            ScrcpySessionManager.appendLog("err:$streamId", ln.take(260))
                        }
                    }
                    val summary = if (errOut.isNotEmpty()) {
                        val lines = errOut.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                        val keyIdx = lines.indexOfFirst {
                            it.contains("Abort message:", ignoreCase = true) ||
                                it.contains("Check failed", ignoreCase = true) ||
                                it.contains("FATAL", ignoreCase = true) ||
                                it.contains("FORTIFY", ignoreCase = true) ||
                                it.contains("Exception") ||
                                it.contains("Error") ||
                                it.contains("ERROR") ||
                                it.contains("Failed") ||
                                it.contains("Permission") ||
                                it.contains("denied")
                        }
                        val causedLine = lines.drop(if (keyIdx >= 0) keyIdx + 1 else 0).firstOrNull {
                            it.startsWith("Caused by:", ignoreCase = true)
                        }
                        val rawSummary = when {
                            keyIdx >= 0 && causedLine != null -> "${lines[keyIdx]} | $causedLine"
                            keyIdx >= 0 -> lines[keyIdx]
                            lines.lastOrNull().equals("Aborted", ignoreCase = true) -> {
                                val ctx = lines.takeLast(3).joinToString(" | ")
                                val extra = lastStdoutErrorLine.ifEmpty { lastStdoutLine }
                                if (extra.isNotEmpty() && !ctx.contains(extra)) "$ctx | $extra (exit $code)" else "$ctx (exit $code)"
                            }
                            else -> "${lines.lastOrNull() ?: "scrcpy-server exited"} (exit $code)"
                        }
                        rawSummary.take(220)
                    } else if (lastStdoutErrorLine.isNotEmpty()) {
                        lastStdoutErrorLine
                    } else if (lastStdoutLine.isNotEmpty()) {
                        lastStdoutLine
                    } else {
                        "scrcpy-server exited ($code)"
                    }
                    procStderrSummary = summary
                    ScrcpySessionManager.appendLog("exit:$streamId", "code=$code summary=$summary")
                    var crashDetail = ""
                    val isAbortExit = code == 134 || code == 139 ||
                        summary.contains("Aborted", ignoreCase = true) ||
                        summary.contains("SIGABRT", ignoreCase = true)
                    if (isAbortExit && (execMode == PrivilegedBridge.MODE_ROOT || execMode == PrivilegedBridge.MODE_SHIZUKU)) {
                        try {
                            val jarDiag = PrivilegedBridge.runShellCommandOutput(
                                execMode,
                                "ls -la '$effectiveServerPath' 2>&1; ps -ef 2>/dev/null | grep '[s]crcpy' || true"
                            ).orEmpty().trim()
                            if (jarDiag.isNotEmpty()) {
                                jarDiag.lineSequence().take(6).forEach { ln ->
                                    ScrcpySessionManager.appendLog("diag:$streamId", ln.trim().take(260))
                                }
                            }
                            val rawCrash = PrivilegedBridge.runShellCommandOutput(
                                execMode,
                                "logcat -d -b crash -t 90 2>/dev/null || true"
                            ).orEmpty()
                            val crashLines = rawCrash.lineSequence()
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                                .toList()
                            // Prioritize Abort message / exception cause over register dumps & generic signal 6 lines.
                            val abortLines = crashLines.filter {
                                it.contains("Abort message:", ignoreCase = true) ||
                                    it.contains("No pending exception", ignoreCase = true) ||
                                    it.contains("FATAL EXCEPTION", ignoreCase = true) ||
                                    it.contains("Check failed", ignoreCase = true) ||
                                    it.contains("Cmdline:", ignoreCase = true) ||
                                    it.contains("Caused by:", ignoreCase = true) ||
                                    it.contains("UnsupportedOperationException", ignoreCase = true) ||
                                    it.contains("IllegalStateException", ignoreCase = true) ||
                                    it.contains("SecurityException", ignoreCase = true) ||
                                    it.contains("ClassNotFoundException", ignoreCase = true) ||
                                    it.contains("NoClassDefFoundError", ignoreCase = true)
                            }
                            abortLines.takeLast(10).forEach { ln ->
                                ScrcpySessionManager.appendLog("crash:$streamId", ln.take(360))
                            }
                            val backtraceLines = crashLines.filter {
                                it.contains("backtrace:", ignoreCase = true) ||
                                    it.contains("#0") ||
                                    it.contains("Fatal signal", ignoreCase = true)
                            }
                            backtraceLines.takeLast(8).forEach { ln ->
                                ScrcpySessionManager.appendLog("bt:$streamId", ln.take(260))
                            }
                            crashDetail = abortLines.lastOrNull {
                                it.contains("Abort message:", ignoreCase = true) ||
                                    it.contains("No pending exception", ignoreCase = true) ||
                                    it.contains("FATAL EXCEPTION", ignoreCase = true) ||
                                    it.contains("Check failed", ignoreCase = true) ||
                                    it.contains("Caused by:", ignoreCase = true) ||
                                    it.contains("Exception", ignoreCase = true) ||
                                    it.contains("Error", ignoreCase = true)
                            }.orEmpty().ifEmpty {
                                crashLines.lastOrNull { it.contains("Fatal signal", ignoreCase = true) }.orEmpty()
                            }.take(240)
                        } catch (_: Throwable) {
                        }
                    }
                    val finalSummary = if (crashDetail.isNotEmpty() && !summary.contains(crashDetail)) {
                        "$summary | $crashDetail".take(260)
                    } else {
                        summary
                    }
                    procStderrSummary = finalSummary
                    if (running.get()) {
                        lastError = finalSummary
                    }
                    maybeMarkUhidFailureAndRetry(finalSummary)
                    val isMissingJarCrash = finalSummary.contains("ClassNotFoundException", ignoreCase = true) ||
                        finalSummary.contains("No such file or directory", ignoreCase = true)
                    if (isMain && withAudio && !audioDisabledAfterCrash && running.get() && instanceRunId.get() == myRunId &&
                        (isAbortExit || lastVideoFrameMs == 0L)
                    ) {
                        if (!isMissingJarCrash) {
                            audioDisabledAfterCrash = true
                        }
                        audioStatus = "error"
                        audioError = "Audio failed ($finalSummary). Running video-only; see Logs.".take(220)
                        lastError = ""
                        ScrcpySessionManager.appendLog("audio:$streamId", "auto-fallback to audio=false after crash (missingJar=$isMissingJarCrash): $finalSummary")
                        val fallbackCtx = appContext ?: ScrcpySessionManager.getSavedAppContext()
                        if (fallbackCtx != null) {
                            skippingStopForFallback = true
                            audioFallbackPending = true
                            Thread({
                                try {
                                    SystemClock.sleep(400L)
                                    val ok = synchronized(serverSwapLock) {
                                        if (!running.get() || instanceRunId.get() != myRunId) return@synchronized false
                                        launchServerProcessLocked(
                                            context = fallbackCtx,
                                            execMode = execMode,
                                            serverPath = effectiveServerPath,
                                            withAudio = false,
                                            resetRuntimeFlags = false
                                        )
                                    }
                                    if (!ok && running.get()) {
                                        stop("audio_fallback_failed")
                                    } else {
                                        try { onChange() } catch (_: Throwable) {}
                                    }
                                } catch (_: Throwable) {
                                    if (running.get()) stop("audio_fallback_err")
                                }
                            }, "MyServer-AudioFallback-$streamId").apply {
                                isDaemon = true
                                start()
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (instanceRunId.get() == myRunId) {
                    val msg = "scrcpy-server error: ${t.message ?: t.javaClass.simpleName}"
                    procStderrSummary = msg
                    if (running.get() && lastError.isEmpty()) {
                        lastError = msg
                    }
                }
            } finally {
                myLatch.countDown()
                if (!skippingStopForFallback && running.get() && instanceRunId.get() == myRunId) {
                    stop("scrcpy_proc_exit")
                }
            }
        }, "MyServer-ScrcpyProc-$streamId").apply {
            isDaemon = true
            start()
        }

        readerThread = Thread({
            connectAndPumpVideo(socketName, probeUhid, withAudio, myRunId)
        }, "MyServer-ScrcpyVid-$streamId").apply {
            isDaemon = true
            start()
        }

        return true
    }

    private fun connectAndPumpVideo(socketName: String, enableUhidKeyboard: Boolean, withAudio: Boolean, myRunId: Long) {
        var connected = false
        for (attempt in 0 until 40) {
            if (!running.get() || instanceRunId.get() != myRunId) return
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
            if (instanceRunId.get() != myRunId) return
            if (lastError.isEmpty()) lastError = "scrcpy-server LocalSocket timed out ($socketName)"
            ScrcpySessionManager.appendLog("sock:$streamId", lastError)
            stop("socket_timeout")
            return
        }

        try {
            val vs = videoSocket ?: return
            // Connect tunnel_forward sockets in strict order BEFORE reading headers:
            // 1) videoSocket  2) audioSocket (only if withAudio)  3) controlSocket
            if (withAudio) {
                try {
                    val asock = LocalSocket()
                    asock.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                    audioSocket = asock
                    audioStatus = "connected"
                    audioError = ""
                    ScrcpySessionManager.appendLog("audio:$streamId", "socket connected")
                    startAudioPump(asock, myRunId)
                } catch (t: Throwable) {
                    audioStatus = "error"
                    audioError = "audio socket failed: ${t.message ?: t.javaClass.simpleName}".take(160)
                    ScrcpySessionManager.appendLog("audio:$streamId", audioError)
                    try { onChange() } catch (_: Throwable) {}
                }
            }
            var pendingControlOut: DataOutputStream? = null
            try {
                val cs = LocalSocket()
                cs.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                controlSocket = cs
                val out = DataOutputStream(cs.outputStream)
                controlOut = out
                pendingControlOut = out
                controlInThread = Thread({
                    try {
                        val ins = cs.inputStream
                        val buf = ByteArray(1024)
                        while (running.get() && instanceRunId.get() == myRunId && ins.read(buf) != -1) {
                            // Drain DeviceMessage output (clipboard / UHID LED reports)
                        }
                    } catch (_: Throwable) {
                    }
                }, "MyServer-ScrcpyCtlIn-$streamId").apply {
                    isDaemon = true
                    start()
                }
                uhidKeyboardActive = false
                keyboardMode = "inject_meta"
                controlStatus = "connected"
                controlError = ""
                if (isPhysicalScreenOff) {
                    try {
                        writeSetDisplayPower(out, false)
                    } catch (_: Throwable) {
                    }
                }
                if (spec.displayMode.equals("virtual", ignoreCase = true) && !spec.appPackage.isNullOrBlank()) {
                    if (appLaunched.compareAndSet(false, true)) {
                        try {
                            writeStartApp(out, spec.appPackage, spec.forceStop)
                        } catch (t: Throwable) {
                            controlError = "start_app failed: ${t.message ?: t.javaClass.simpleName}".take(160)
                        }
                    }
                }
                startControlPump(myRunId)
                try { onChange() } catch (_: Throwable) {}
            } catch (t: Throwable) {
                controlStatus = "error"
                keyboardMode = "error"
                controlError = "control socket failed: ${t.message ?: t.javaClass.simpleName}".take(160)
                try { onChange() } catch (_: Throwable) {}
            }

            val dis = DataInputStream(vs.inputStream)
            // 4B codec_id ("h264") + 12B writeSessionMeta([PACKET_FLAG_SESSION | width][height])
            val codecId = dis.readInt()
            if (codecId != ScrcpySessionManager.VIDEO_CODEC_ID_H264) {
                lastError = "Unsupported scrcpy video codec: 0x${Integer.toHexString(codecId)}"
                return
            }

            // Suppress soft keyboard while a privileged stream session is active (even on inject_meta fallback),
            // and initialize UHID external keyboard ONLY after video stream header is alive so a broken /dev/uhid
            // or SELinux rule can never mask or kill startup before frame 0.
            if ((activeMode == "shizuku" || activeMode == "root") && !softImeSuppressedForSession) {
                softImeExecMode = activeMode
                softImeSuppressedForSession = ScrcpySessionManager.acquireSoftKeyboardSuppression(activeMode)
            }
            val ctlOut = pendingControlOut
            if (enableUhidKeyboard && ctlOut != null) {
                try {
                    uhidSentForSession = true
                    writeUhidCreateKeyboard(ctlOut)
                    uhidKeyboardActive = true
                    keyboardMode = "uhid"
                    ScrcpySessionManager.lastUhidError = ""
                    ScrcpySessionManager.appendLog("uhid:$streamId", "UHID keyboard created mode=$activeMode")
                    try { onChange() } catch (_: Throwable) {}
                } catch (t: Throwable) {
                    uhidKeyboardActive = false
                    uhidSentForSession = false
                    keyboardMode = "inject_meta"
                    ScrcpySessionManager.lastUhidError = (t.message ?: t.javaClass.simpleName).take(180)
                    ScrcpySessionManager.appendLog("uhid:$streamId", "UHID create failed: ${ScrcpySessionManager.lastUhidError}")
                }
            }

            while (running.get() && instanceRunId.get() == myRunId) {
                val ptsAndFlags = dis.readLong()
                val sizeOrHeight = dis.readInt()
                if ((ptsAndFlags and ScrcpySessionManager.PACKET_FLAG_SESSION) != 0L) {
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
                val isConfig = (ptsAndFlags and ScrcpySessionManager.PACKET_FLAG_CONFIG) != 0L
                val isKey = (ptsAndFlags and ScrcpySessionManager.PACKET_FLAG_KEY_FRAME) != 0L
                if (!isConfig) {
                    lastVideoFrameMs = SystemClock.elapsedRealtime()
                }
                if (!isPrivacyPaused || isConfig) {
                    pushVideoFrame(data, isKey && !isConfig)
                }
            }
        } catch (t: Throwable) {
            if (running.get() && instanceRunId.get() == myRunId) {
                if (t is java.io.EOFException) {
                    // Wait briefly for scrcpy-server process stderr/stdout summary so we never mask the real error.
                    try { procDoneLatch.await(850L, TimeUnit.MILLISECONDS) } catch (_: Throwable) {}
                    try { stdoutThread?.join(200L) } catch (_: Throwable) {}
                    val realErr = procStderrSummary
                        .ifEmpty { lastStdoutErrorLine }
                        .ifEmpty { lastStdoutLine }
                    maybeMarkUhidFailureAndRetry(realErr)
                    if (lastError.isEmpty()) {
                        lastError = if (realErr.isNotEmpty()) {
                            realErr
                        } else {
                            "video stream closed: EOFException" + (procExitCode?.let { " (exit $it)" } ?: "")
                        }
                    }
                } else if (lastError.isEmpty()) {
                    lastError = "video stream closed: ${t.message ?: t.javaClass.simpleName}"
                }
            }
        } finally {
            if (!audioFallbackPending && running.get() && instanceRunId.get() == myRunId) stop("video_stream_closed")
        }
    }

    private fun startAudioPump(sock: LocalSocket, myRunId: Long) {
        audioThread = Thread({
            try {
                val adis = DataInputStream(sock.inputStream)
                val codecId = adis.readInt()
                if (codecId != ScrcpySessionManager.AUDIO_CODEC_ID_OPUS) {
                    if (instanceRunId.get() == myRunId) {
                        audioStatus = "error"
                        audioError = if (codecId == 0) {
                            "audio disabled by device or capture policy"
                        } else {
                            "unsupported scrcpy audio codec: 0x${Integer.toHexString(codecId)}"
                        }
                        try { onChange() } catch (_: Throwable) {}
                    }
                    return@Thread
                }
                while (running.get() && instanceRunId.get() == myRunId) {
                    val ptsAndFlags = adis.readLong()
                    val len = adis.readInt()
                    if ((ptsAndFlags and ScrcpySessionManager.PACKET_FLAG_SESSION) != 0L) continue
                    if (len <= 0) continue
                    if (len > 512 * 1024) {
                        if (instanceRunId.get() == myRunId) {
                            audioStatus = "error"
                            audioError = "audio stream desync (len=$len)"
                            try { onChange() } catch (_: Throwable) {}
                        }
                        break
                    }
                    val data = ByteArray(len)
                    adis.readFully(data)
                    val isConfig = (ptsAndFlags and ScrcpySessionManager.PACKET_FLAG_CONFIG) != 0L
                    if (!isConfig && !isPrivacyPaused) {
                        pushAudioPacket(data)
                    }
                }
            } catch (t: Throwable) {
                if (running.get() && instanceRunId.get() == myRunId && audioError.isEmpty()) {
                    audioStatus = "closed"
                    audioError = "audio stream closed: ${t.message ?: t.javaClass.simpleName}".take(160)
                    try { onChange() } catch (_: Throwable) {}
                }
            }
        }, "MyServer-ScrcpyAud-$streamId").apply {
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
            out.writeByte(2)
            out.writeByte(action)
            out.writeLong(0L)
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
        val hscroll = (dx.toFloat() / 120f / 16f).coerceIn(-1f, 1f)
        val vscroll = (dy.toFloat() / 120f / 16f).coerceIn(-1f, 1f)
        val hFixed = (hscroll * 32767f).toInt().coerceIn(-32768, 32767)
        val vFixed = (vscroll * 32767f).toInt().coerceIn(-32768, 32767)
        synchronized(out) {
            out.writeByte(3)
            out.writeInt(x)
            out.writeInt(y)
            out.writeShort(w)
            out.writeShort(h)
            out.writeShort(hFixed)
            out.writeShort(vFixed)
            out.writeInt(0)
            out.flush()
        }
    }

    private fun updateMetaFlags(scancode: Int, extended: Boolean, pressed: Boolean): Boolean {
        synchronized(keyboardLock) {
            when {
                !extended && scancode == 0x1D -> { metaCtrlLeft = pressed; return true }
                extended && scancode == 0x1D -> { metaCtrlRight = pressed; return true }
                !extended && scancode == 0x2A -> { metaShiftLeft = pressed; return true }
                !extended && scancode == 0x36 -> { metaShiftRight = pressed; return true }
                !extended && scancode == 0x38 -> { metaAltLeft = pressed; return true }
                extended && scancode == 0x38 -> { metaAltRight = pressed; return true }
                extended && scancode == 0x5B -> { metaMetaLeft = pressed; return true }
                extended && scancode == 0x5C -> { metaMetaRight = pressed; return true }
                !extended && scancode == 0x3A -> { if (pressed) metaCapsLock = !metaCapsLock; return false }
                else -> return false
            }
        }
    }

    private fun startControlPump(myRunId: Long) {
        inputThread = Thread({
            while (running.get() && instanceRunId.get() == myRunId) {
                val raw = pollInputEventJson()
                if (raw.isNullOrBlank()) {
                    SystemClock.sleep(6L)
                    continue
                }
                try {
                    val out = controlOut ?: continue
                    val obj = JSONObject(raw)
                    when (obj.optString("kind")) {
                        "privacy_paused" -> {
                            isPrivacyPaused = obj.optBoolean("paused", false)
                            if (isPrivacyPaused) {
                                releaseAllInputs(out)
                            }
                            try { onChange() } catch (_: Throwable) {}
                        }
                        "display_power" -> {
                            val on = obj.optBoolean("on", true)
                            writeSetDisplayPower(out, on)
                            isPhysicalScreenOff = !on
                            try { onChange() } catch (_: Throwable) {}
                        }
                        "request_keyframe" -> {
                            val nowMs = SystemClock.elapsedRealtime()
                            // Allow prompt PLI recovery during motion (450ms cooldown)
                            // so packet loss never stays corrupted ("TV rusak") for 1.5s+.
                            if (nowMs - lastResetVideoMs >= 450L) {
                                lastResetVideoMs = nowMs
                                synchronized(out) {
                                    out.writeByte(ScrcpySessionManager.SC_CONTROL_MSG_TYPE_RESET_VIDEO)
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
                            if (uhidKeyboardActive) {
                                val reportSnapshot: ByteArray? = synchronized(keyboardLock) {
                                    val modBit = ScrcpySessionManager.scancodeToHidModBit(sc, ext)
                                    val changed = if (modBit != 0) {
                                        val nextMods = if (pressed) (uhidMods or modBit) else (uhidMods and modBit.inv())
                                        if (nextMods != uhidMods) {
                                            uhidMods = nextMods
                                            true
                                        } else {
                                            false
                                        }
                                    } else {
                                        val usage = ScrcpySessionManager.mapScancodeToHidUsage(sc, ext)
                                        if (usage > 0) {
                                            if (pressed) {
                                                if (uhidKeys.contains(usage)) {
                                                    false
                                                } else if (uhidKeys.size < 6) {
                                                    uhidKeys.add(usage)
                                                    true
                                                } else {
                                                    false
                                                }
                                            } else {
                                                uhidKeys.remove(usage)
                                            }
                                        } else {
                                            false
                                        }
                                    }
                                    if (changed) {
                                        ByteArray(8).also { buf ->
                                            buf[0] = (uhidMods and 0xFF).toByte()
                                            buf[1] = 0
                                            for (i in 0 until minOf(6, uhidKeys.size)) {
                                                buf[2 + i] = (uhidKeys[i] and 0xFF).toByte()
                                            }
                                        }
                                    } else {
                                        null
                                    }
                                }
                                if (reportSnapshot != null) {
                                    writeUhidKeyboardReport(out, reportSnapshot)
                                }
                            } else {
                                updateMetaFlags(sc, ext, pressed)
                                val keyCode = ScrcpySessionManager.mapScancodeToAndroidKeyCode(sc, ext)
                                if (keyCode > 0) {
                                    val metaState = buildAndroidMetaState()
                                    synchronized(out) {
                                        out.writeByte(ScrcpySessionManager.SC_CONTROL_MSG_TYPE_INJECT_KEYCODE)
                                        out.writeByte(if (pressed) android.view.KeyEvent.ACTION_DOWN else android.view.KeyEvent.ACTION_UP)
                                        out.writeInt(keyCode)
                                        out.writeInt(0)
                                        out.writeInt(metaState)
                                        out.flush()
                                    }
                                }
                            }
                        }
                        "unicode_text" -> {
                            val text = obj.optString("text", "")
                            if (text.isNotEmpty()) {
                                val utf8 = text.toByteArray(Charsets.UTF_8)
                                if (utf8.size <= 300) {
                                    synchronized(out) {
                                        out.writeByte(ScrcpySessionManager.SC_CONTROL_MSG_TYPE_INJECT_TEXT)
                                        out.writeInt(utf8.size)
                                        out.write(utf8)
                                        out.flush()
                                    }
                                }
                            }
                        }
                        "release_all" -> {
                            releaseAllInputs(out)
                        }
                        "resize_display" -> {
                            if (!isMain && spec.displayMode.equals("virtual", ignoreCase = true)) {
                                val reqW = obj.optInt("width", 0)
                                val reqH = obj.optInt("height", 0)
                                if (reqW > 0 && reqH > 0) {
                                    val safeW = (reqW.coerceIn(320, 1920) and 0xFFFE)
                                    val safeH = (reqH.coerceIn(320, 1920) and 0xFFFE)
                                    val nowMs = SystemClock.elapsedRealtime()
                                    val changed = safeW != lastRequestedResizeW || safeH != lastRequestedResizeH
                                    if (changed && (lastResizeDisplayMs == 0L || nowMs - lastResizeDisplayMs >= 350L)) {
                                        lastResizeDisplayMs = nowMs
                                        lastRequestedResizeW = safeW
                                        lastRequestedResizeH = safeH
                                        writeResizeDisplay(out, safeW, safeH)
                                    }
                                }
                            }
                        }
                        "android_nav" -> {
                            val navAction = obj.optInt("action", 0)
                            val singleByteMsg = when (navAction) {
                                7 -> ScrcpySessionManager.SC_CONTROL_MSG_TYPE_EXPAND_NOTIFICATION_PANEL
                                8 -> ScrcpySessionManager.SC_CONTROL_MSG_TYPE_EXPAND_SETTINGS_PANEL
                                9 -> ScrcpySessionManager.SC_CONTROL_MSG_TYPE_COLLAPSE_PANELS
                                10 -> ScrcpySessionManager.SC_CONTROL_MSG_TYPE_ROTATE_DEVICE
                                else -> -1
                            }
                            if (singleByteMsg >= 0) {
                                synchronized(out) {
                                    out.writeByte(singleByteMsg)
                                    out.flush()
                                }
                            } else {
                                val keyCode = when (navAction) {
                                    0 -> android.view.KeyEvent.KEYCODE_BACK
                                    1 -> android.view.KeyEvent.KEYCODE_HOME
                                    2 -> android.view.KeyEvent.KEYCODE_APP_SWITCH
                                    3 -> android.view.KeyEvent.KEYCODE_VOLUME_UP
                                    4 -> android.view.KeyEvent.KEYCODE_VOLUME_DOWN
                                    5 -> android.view.KeyEvent.KEYCODE_POWER
                                    6 -> android.view.KeyEvent.KEYCODE_MENU
                                    11 -> android.view.KeyEvent.KEYCODE_VOLUME_MUTE
                                    12 -> android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                                    else -> -1
                                }
                                if (keyCode > 0) {
                                    synchronized(out) {
                                        out.writeByte(0)
                                        out.writeByte(android.view.KeyEvent.ACTION_DOWN)
                                        out.writeInt(keyCode)
                                        out.writeInt(0)
                                        out.writeInt(0)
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
                    }
                } catch (_: Throwable) {
                }
            }
        }, "MyServer-ScrcpyIn-$streamId").apply {
            isDaemon = true
            start()
        }
    }

    fun toStatusJson(): JSONObject {
        return JSONObject().apply {
            put("streamId", streamId)
            put("displayMode", spec.displayMode)
            put("appPackage", spec.appPackage ?: JSONObject.NULL)
            put("audioEnabled", spec.audioEnabled)
            put("running", running.get())
            put("engine", activeMode)
            put("activeScid", activeScid)
            put("privacyPaused", isPrivacyPaused)
            put("screenOff", isPhysicalScreenOff)
            put("audioStatus", audioStatus)
            put("controlStatus", controlStatus)
            put("keyboardMode", keyboardMode)
            put("audioError", audioError)
            put("controlError", controlError)
            put("lastError", lastError)
            put("width", videoWidth)
            put("height", videoHeight)
        }
    }

    fun stop(reason: String = "manual_stop") {
        if (!running.getAndSet(false)) return
        lastStopReason = reason
        ScrcpySessionManager.appendLog("stop:$streamId", "reason=$reason mode=$activeMode lastError=$lastError")
        instanceRunId.incrementAndGet()
        val oldProc = serverProc
        val oldScid = activeScid
        val oldMode = activeMode
        appContext = null
        activeMode = "none"
        activeScid = ""
        currentServerAudio = false
        audioStatus = "idle"
        controlStatus = "idle"
        keyboardMode = "idle"
        isPrivacyPaused = false
        pointerPressed = false
        val outRef = controlOut
        if (isPhysicalScreenOff && outRef != null) {
            try {
                writeSetDisplayPower(outRef, true)
            } catch (_: Throwable) {
            }
        }
        isPhysicalScreenOff = false
        if (uhidKeyboardActive && outRef != null) {
            uhidKeyboardActive = false
            try {
                resetKeyboardState()
                writeUhidKeyboardReport(outRef, ByteArray(8))
                writeUhidDestroyKeyboard(outRef)
            } catch (_: Throwable) {
            }
        } else {
            uhidKeyboardActive = false
            resetKeyboardState()
        }
        if (softImeSuppressedForSession) {
            softImeSuppressedForSession = false
            val modeToRestore = softImeExecMode
            softImeExecMode = "none"
            ScrcpySessionManager.releaseSoftKeyboardSuppression(modeToRestore)
        }
        try { oldProc?.destroyForcibly() } catch (_: Throwable) {}
        serverProc = null
        try { controlSocket?.close() } catch (_: Throwable) {}
        controlSocket = null
        controlOut = null
        try { audioSocket?.close() } catch (_: Throwable) {}
        audioSocket = null
        try { videoSocket?.close() } catch (_: Throwable) {}
        videoSocket = null
        if (oldProc != null && oldScid.isNotEmpty() &&
            (oldMode == PrivilegedBridge.MODE_SHIZUKU || oldMode == PrivilegedBridge.MODE_ROOT)
        ) {
            Thread({
                val exited = try { oldProc.waitFor(200L, TimeUnit.MILLISECONDS) } catch (_: Throwable) { false }
                if (!exited) {
                    try { PrivilegedBridge.runShellCommand(oldMode, "pkill -f '[s]cid=$oldScid' || true") } catch (_: Throwable) {}
                }
            }, "MyServer-ScrcpyReap-$streamId").apply {
                isDaemon = true
                start()
            }
        }
        stopRustHost()
        if (!isMain && lastVideoFrameMs == 0L && lastError.isNotEmpty()) {
            if (startupFailureReported.compareAndSet(false, true)) {
                try { onStartupFailure?.invoke(spec, lastError) } catch (_: Throwable) {}
            }
        }
        onTerminated(streamId, this)
        try { onChange() } catch (_: Throwable) {}
        try {
            readerThread?.join(200L)
            stdoutThread?.join(150L)
            audioThread?.join(200L)
            controlInThread?.join(150L)
            inputThread?.join(200L)
        } catch (_: Throwable) {
        }
        readerThread = null
        stdoutThread = null
        audioThread = null
        controlInThread = null
        inputThread = null
    }
}

/**
 * Multi-session coordinator managing up to [MAX_CONCURRENT_STREAMS] concurrent
 * `scrcpy-server v5.2` processes (`main` + optional virtual app displays).
 */
object ScrcpySessionManager {
    const val MAIN_STREAM_ID = "main"
    const val MAX_CONCURRENT_STREAMS = 3

    // Exact wire flags from Genymobile/scrcpy v5.2 Streamer.java
    internal const val PACKET_FLAG_SESSION = 1L shl 63
    internal const val PACKET_FLAG_CONFIG = 1L shl 62
    internal const val PACKET_FLAG_KEY_FRAME = 1L shl 61
    internal const val VIDEO_CODEC_ID_H264 = 0x68323634
    internal const val AUDIO_CODEC_ID_OPUS = 0x6f707573
    internal const val SC_CONTROL_MSG_TYPE_INJECT_KEYCODE = 0
    internal const val SC_CONTROL_MSG_TYPE_INJECT_TEXT = 1
    internal const val SC_CONTROL_MSG_TYPE_EXPAND_NOTIFICATION_PANEL = 5
    internal const val SC_CONTROL_MSG_TYPE_EXPAND_SETTINGS_PANEL = 6
    internal const val SC_CONTROL_MSG_TYPE_COLLAPSE_PANELS = 7
    internal const val SC_CONTROL_MSG_TYPE_SET_DISPLAY_POWER = 10
    internal const val SC_CONTROL_MSG_TYPE_ROTATE_DEVICE = 11
    internal const val SC_CONTROL_MSG_TYPE_UHID_CREATE = 12
    internal const val SC_CONTROL_MSG_TYPE_UHID_INPUT = 13
    internal const val SC_CONTROL_MSG_TYPE_UHID_DESTROY = 14
    internal const val SC_CONTROL_MSG_TYPE_START_APP = 16
    internal const val SC_CONTROL_MSG_TYPE_RESET_VIDEO = 17
    internal const val SC_CONTROL_MSG_TYPE_RESIZE_DISPLAY = 21
    internal const val UHID_KEYBOARD_ID = 1

    // Exact USB HID Boot Keyboard Report Descriptor from Genymobile/scrcpy v5.2 hid_keyboard.c (63 bytes)
    internal val HID_KEYBOARD_REPORT_DESC = byteArrayOf(
        0x05, 0x01, 0x09, 0x06, 0xA1.toByte(), 0x01,
        0x05, 0x07, 0x19, 0xE0.toByte(), 0x29, 0xE7.toByte(),
        0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95.toByte(), 0x08, 0x81.toByte(), 0x02,
        0x75, 0x08, 0x95.toByte(), 0x01, 0x81.toByte(), 0x01,
        0x05, 0x08, 0x19, 0x01, 0x29, 0x05, 0x75, 0x01, 0x95.toByte(), 0x05, 0x91.toByte(), 0x02,
        0x75, 0x03, 0x95.toByte(), 0x01, 0x91.toByte(), 0x01,
        0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x15, 0x00, 0x25, 0x65,
        0x75, 0x08, 0x95.toByte(), 0x06, 0x81.toByte(), 0x00,
        0xC0.toByte()
    )

    private const val PREFS_NAME = "myserver_screen_host"
    private const val KEY_UHID_DISABLED_FP = "uhid_disabled_fingerprint"
    private const val KEY_UHID_DISABLED_FP_PREFIX = "uhid_disabled_fingerprint_"
    private const val KEY_ALWAYS_ON = "host_always_on"
    private const val KEY_LAST_CONFIG_JSON = "host_last_config_json"
    private const val MAX_LOG_LINES = 300

    private val logLock = Any()
    private val logBuffer: ArrayDeque<String> = ArrayDeque(MAX_LOG_LINES)

    private fun logTimestamp(): String {
        val cal = java.util.Calendar.getInstance()
        return String.format(
            java.util.Locale.US,
            "%02d:%02d:%02d.%03d",
            cal.get(java.util.Calendar.HOUR_OF_DAY),
            cal.get(java.util.Calendar.MINUTE),
            cal.get(java.util.Calendar.SECOND),
            cal.get(java.util.Calendar.MILLISECOND)
        )
    }

    internal fun appendLog(tag: String, msg: String) {
        val clean = msg.replace('\r', ' ').replace('\n', ' ').trim().take(600)
        if (clean.isEmpty()) return
        val line = "[${logTimestamp()}] [$tag] $clean"
        synchronized(logLock) {
            while (logBuffer.size >= MAX_LOG_LINES) {
                logBuffer.removeFirst()
            }
            logBuffer.addLast(line)
        }
    }

    fun getLogsArray(): List<String> {
        return synchronized(logLock) { logBuffer.toList() }
    }

    fun clearLogs() {
        synchronized(logLock) {
            logBuffer.clear()
        }
    }

    private val imeSuppressionLock = Any()
    private var imeSuppressionCount: Int = 0
    private var savedShowImeWithHardKeyboard: String? = null

    private val secureRandom = SecureRandom()
    private val sessions = ConcurrentHashMap<String, ScrcpyHostInstance>()
    private val signalPumpRunning = AtomicBoolean(false)
    private val uhidRetriedThisStart = AtomicBoolean(false)
    private var signalPumpThread: Thread? = null
    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var lastAudioDemand: Boolean = false

    @Volatile
    private var baseHostConfigJson: String = "{}"

    @Volatile
    var lastError: String = ""
        private set

    @Volatile
    var lastStopReason: String = ""
        private set

    private val uhidDisabledModes: MutableSet<String> = ConcurrentHashMap.newKeySet()

    @Volatile
    var uhidDisabledByCrash: Boolean = false

    @Volatile
    var lastUhidError: String = ""

    @Volatile
    var onStateChanged: (() -> Unit)? = null

    internal fun getSavedAppContext(): Context? = appContext

    internal fun isAlwaysOnEnabled(context: Context): Boolean {
        return try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_ALWAYS_ON, false)
        } catch (_: Throwable) {
            false
        }
    }

    internal fun setAlwaysOnEnabled(context: Context, enabled: Boolean) {
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ALWAYS_ON, enabled)
                .commit()
        } catch (_: Throwable) {
        }
    }

    internal fun saveHostConfigJson(context: Context, configJson: String) {
        if (configJson.isBlank()) return
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_CONFIG_JSON, configJson)
                .apply()
        } catch (_: Throwable) {
        }
    }

    internal fun getSavedHostConfigJson(context: Context): String? {
        return try {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_CONFIG_JSON, null)
            if (raw.isNullOrBlank()) null else raw
        } catch (_: Throwable) {
            null
        }
    }

    private fun normalizeUhidExecMode(execMode: String): String {
        val m = execMode.trim().lowercase()
        return if (m == "root" || m == "shizuku") m else "default"
    }

    internal fun currentPreferredExecMode(context: Context? = appContext): String {
        val shizukuOk = PrivilegedBridge.isShizukuAuthorized()
        val rootOk = PrivilegedBridge.isRootAvailable()
        if (shizukuOk && rootOk && context != null &&
            isUhidDisabledForDevice(context, PrivilegedBridge.MODE_SHIZUKU) &&
            !isUhidDisabledForDevice(context, PrivilegedBridge.MODE_ROOT)
        ) {
            return PrivilegedBridge.MODE_ROOT
        }
        return when {
            shizukuOk -> PrivilegedBridge.MODE_SHIZUKU
            rootOk -> PrivilegedBridge.MODE_ROOT
            else -> PrivilegedBridge.MODE_STANDARD
        }
    }

    internal fun isUhidDisabledForDevice(context: Context, execMode: String = currentPreferredExecMode()): Boolean {
        val normMode = normalizeUhidExecMode(execMode)
        if (normMode == "default") return false
        if (uhidDisabledModes.contains(normMode)) return true
        return try {
            val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val saved = sp.getString("$KEY_UHID_DISABLED_FP_PREFIX$normMode", null)
            val matches = !saved.isNullOrEmpty() && saved == android.os.Build.FINGERPRINT
            if (matches) {
                uhidDisabledModes.add(normMode)
                uhidDisabledByCrash = true
            }
            matches
        } catch (_: Throwable) {
            false
        }
    }

    internal fun markUhidDisabledForDevice(context: Context?, execMode: String = currentPreferredExecMode()) {
        val normMode = normalizeUhidExecMode(execMode)
        if (normMode == "default") return
        uhidDisabledModes.add(normMode)
        uhidDisabledByCrash = true
        if (context == null) return
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("$KEY_UHID_DISABLED_FP_PREFIX$normMode", android.os.Build.FINGERPRINT)
                .commit()
        } catch (_: Throwable) {
        }
    }

    internal fun resetUhidDisabled(context: Context?) {
        uhidDisabledModes.clear()
        uhidDisabledByCrash = false
        lastUhidError = ""
        lastError = ""
        uhidRetriedThisStart.set(false)
        appendLog("uhid", "manual resetUhidDisabled")
        if (context != null) {
            try {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(KEY_UHID_DISABLED_FP)
                    .remove("${KEY_UHID_DISABLED_FP_PREFIX}shizuku")
                    .remove("${KEY_UHID_DISABLED_FP_PREFIX}root")
                    .commit()
            } catch (_: Throwable) {
            }
        }
        notifyStateChanged()
    }

    internal fun acquireSoftKeyboardSuppression(execMode: String): Boolean {
        if (execMode != "shizuku" && execMode != "root") return false
        synchronized(imeSuppressionLock) {
            if (imeSuppressionCount == 0) {
                val prevRaw = try {
                    PrivilegedBridge.runShellCommandOutput(execMode, "settings get secure show_ime_with_hard_keyboard")?.trim()
                } catch (_: Throwable) {
                    null
                }
                savedShowImeWithHardKeyboard = if (prevRaw == "0" || prevRaw == "1") prevRaw else "1"
                val ok = PrivilegedBridge.runShellCommand(execMode, "settings put secure show_ime_with_hard_keyboard 0")
                if (!ok) {
                    savedShowImeWithHardKeyboard = null
                    return false
                }
            }
            imeSuppressionCount += 1
            return true
        }
    }

    internal fun releaseSoftKeyboardSuppression(execMode: String) {
        val restoreVal: String?
        synchronized(imeSuppressionLock) {
            if (imeSuppressionCount > 0) imeSuppressionCount -= 1
            if (imeSuppressionCount > 0) return
            restoreVal = savedShowImeWithHardKeyboard
            savedShowImeWithHardKeyboard = null
        }
        if (restoreVal == "0" || restoreVal == "1") {
            val mode = when {
                execMode == "shizuku" || execMode == "root" -> execMode
                PrivilegedBridge.isShizukuAuthorized() -> PrivilegedBridge.MODE_SHIZUKU
                PrivilegedBridge.isRootAvailable() -> PrivilegedBridge.MODE_ROOT
                else -> PrivilegedBridge.MODE_STANDARD
            }
            if (mode == "shizuku" || mode == "root") {
                try {
                    PrivilegedBridge.runShellCommand(mode, "settings put secure show_ime_with_hard_keyboard $restoreVal")
                } catch (_: Throwable) {
                }
            }
        }
    }

    internal fun generateScidHex(): String {
        val positive = secureRandom.nextInt() and 0x7FFFFFFF
        val nonZero = if (positive == 0) 1 else positive
        return String.format("%08x", nonZero)
    }

    private fun writeJarViaPrivilegedStdin(execMode: String, sourceFile: File, tmpPath: String): Boolean {
        var proc: Process? = null
        return try {
            proc = PrivilegedBridge.spawnPrivilegedProcess(
                execMode,
                "rm -f '$tmpPath' && cat > '$tmpPath' && chmod 0444 '$tmpPath'"
            ) ?: return false
            val p = proc
            Thread({
                try {
                    p.inputStream.use { input ->
                        val buf = ByteArray(1024)
                        while (input.read(buf) != -1) {}
                    }
                } catch (_: Throwable) {}
            }, "MyServer-JarOut").apply { isDaemon = true; start() }
            Thread({
                try {
                    p.errorStream.use { input ->
                        val buf = ByteArray(1024)
                        while (input.read(buf) != -1) {}
                    }
                } catch (_: Throwable) {}
            }, "MyServer-JarErr").apply { isDaemon = true; start() }
            sourceFile.inputStream().use { input ->
                p.outputStream.use { output ->
                    input.copyTo(output)
                    output.flush()
                }
            }
            val finished = p.waitFor(5000L, TimeUnit.MILLISECONDS)
            if (!finished) {
                p.destroyForcibly()
                false
            } else {
                p.exitValue() == 0
            }
        } catch (_: Throwable) {
            false
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }

    @Synchronized
    internal fun ensureCachedServerJar(context: Context): File? {
        return try {
            val cacheFile = File(context.codeCacheDir, "scrcpy-server-v${ScrcpyShizukuHost.SCRCPY_VERSION}.jar")
            if (cacheFile.exists() && cacheFile.length() > 0L) {
                val ok = sha256FileHex(cacheFile).equals(ScrcpyShizukuHost.SCRCPY_SERVER_SHA256, ignoreCase = true)
                if (ok) return cacheFile
                try { cacheFile.setWritable(true, true) } catch (_: Throwable) {}
            }
            context.assets.open(ScrcpyShizukuHost.SCRCPY_ASSET_NAME).use { input ->
                FileOutputStream(cacheFile).use { output ->
                    input.copyTo(output)
                }
            }
            val actualHex = sha256FileHex(cacheFile)
            if (!actualHex.equals(ScrcpyShizukuHost.SCRCPY_SERVER_SHA256, ignoreCase = true)) {
                cacheFile.delete()
                lastError = "scrcpy-server SHA-256 mismatch"
                return null
            }
            try {
                cacheFile.setReadable(true, false)
                cacheFile.setWritable(false, false)
            } catch (_: Throwable) {
            }
            cacheFile
        } catch (t: Throwable) {
            lastError = "extract scrcpy-server failed: ${t.message ?: t.javaClass.simpleName}"
            null
        }
    }

    private fun sha256FileHex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Stages a unique per-launch jar `/data/local/tmp/myserver-scrcpy-server-v5.2-<scid>.jar`
     * because `scrcpy-server v5.2` unlinks its own classpath jar during startup (`CleanUp.unlinkSelf`).
     * Sharing a single filename across `main` and virtual `app_*` launches caused
     * `ClassNotFoundException: com.genymobile.scrcpy.Server` (SIGABRT exit 134).
     */
    @Synchronized
    internal fun stageUniqueServerJar(context: Context, execMode: String, scid: String): String? {
        return try {
            val cacheFile = ensureCachedServerJar(context) ?: return null
            val safeScid = scid.replace(Regex("[^0-9a-fA-F]"), "").take(12).ifEmpty { generateScidHex() }
            val tmpPath = "/data/local/tmp/myserver-scrcpy-server-v${ScrcpyShizukuHost.SCRCPY_VERSION}-$safeScid.jar"
            val pipedOk = writeJarViaPrivilegedStdin(execMode, cacheFile, tmpPath)
            val copiedOk = pipedOk || PrivilegedBridge.runShellCommand(
                execMode,
                "rm -f '$tmpPath' && cp '${cacheFile.absolutePath}' '$tmpPath' && chmod 0444 '$tmpPath'"
            )
            if (copiedOk) {
                val hashOut = PrivilegedBridge.runShellCommandOutput(execMode, "sha256sum '$tmpPath'") ?: ""
                if (hashOut.contains(ScrcpyShizukuHost.SCRCPY_SERVER_SHA256, ignoreCase = true)) {
                    return tmpPath
                }
            }
            if (PrivilegedBridge.runShellCommand(execMode, "test -r '${cacheFile.absolutePath}'")) {
                cacheFile.absolutePath
            } else {
                lastError = "Cannot stage scrcpy-server jar via $execMode"
                null
            }
        } catch (t: Throwable) {
            lastError = "stage scrcpy-server failed: ${t.message ?: t.javaClass.simpleName}"
            null
        }
    }

    @Synchronized
    internal fun ensureServerJarPresent(context: Context, execMode: String, currentPath: String): String? {
        return ensureCachedServerJar(context)?.absolutePath ?: currentPath.takeIf { it.isNotBlank() }
    }

    @Synchronized
    private fun extractAndVerifyServerJar(context: Context, execMode: String): String? {
        return ensureCachedServerJar(context)?.absolutePath
    }

    fun isAudioDemandActive(): Boolean = lastAudioDemand

    fun getInstance(streamId: String): ScrcpyHostInstance? = sessions[streamId]

    fun activeCount(): Int = sessions.values.count { it.isRunning() }

    fun anyPrivacyPaused(): Boolean = sessions.values.any { it.isRunning() && it.isPrivacyPaused }

    fun anyPhysicalScreenOff(): Boolean = sessions.values.any { it.isRunning() && it.isPhysicalScreenOff }

    fun primaryActiveMode(): String {
        val main = sessions[MAIN_STREAM_ID]
        if (main != null && main.isRunning()) return main.activeMode
        val any = sessions.values.firstOrNull { it.isRunning() }
        return any?.activeMode ?: "none"
    }

    fun startMain(context: Context, hostConfigJson: String): Boolean {
        baseHostConfigJson = hostConfigJson
        uhidRetriedThisStart.set(false)
        val ok = startStream(
            context = context,
            hostConfigJson = hostConfigJson,
            spec = StreamLaunchSpec(
                streamId = MAIN_STREAM_ID,
                displayMode = "main",
                audioEnabled = true
            )
        )
        if (ok) {
            ensureSignalPumpRunning(context.applicationContext)
        }
        return ok
    }

    private fun sanitizeStreamId(raw: String): String {
        return raw.replace(Regex("[^A-Za-z0-9_-]"), "").take(28)
    }

    private fun classifyStartError(errText: String): String {
        val low = errText.lowercase()
        return when {
            low.contains("maximum ") || low.contains("max_streams") -> "max_streams_reached"
            low.contains("shizuku or root") || low.contains("turbo") -> "turbo_required"
            low.contains("codec") || low.contains("encoder") || low.contains("mediacodec") || low.contains("surface") -> "encoder_init_failed"
            else -> "server_start_failed"
        }
    }

    private fun emitVirtualDisplayError(
        targetClientId: String,
        streamId: String,
        appPackage: String,
        errorCode: String,
        reason: String
    ) {
        if (targetClientId.isBlank()) return
        val parentDevId = try {
            JSONObject(baseHostConfigJson).optString("deviceId", "")
        } catch (_: Throwable) {
            ""
        }
        val payload = JSONObject().apply {
            put("type", "virtual_display_error")
            put("target_device_id", targetClientId)
            if (parentDevId.isNotEmpty()) put("parent_host_device_id", parentDevId)
            if (streamId.isNotEmpty()) put("stream_id", streamId)
            if (appPackage.isNotEmpty()) put("app_package", appPackage)
            put("error", errorCode)
            put("reason", reason.take(160))
        }
        ScreenStreamMultiHostBridge.sendHostSignalJson(payload.toString())
    }

    private fun emitVirtualDisplayClosed(
        targetClientId: String,
        streamId: String,
        appPackage: String,
        reason: String
    ) {
        val parentDevId = try {
            JSONObject(baseHostConfigJson).optString("deviceId", "")
        } catch (_: Throwable) {
            ""
        }
        if (targetClientId.isBlank()) return
        val payload = JSONObject().apply {
            put("type", "virtual_display_closed")
            put("target_device_id", targetClientId)
            if (parentDevId.isNotEmpty()) put("parent_host_device_id", parentDevId)
            put("stream_id", streamId)
            if (appPackage.isNotEmpty()) put("app_package", appPackage)
            put("reason", reason.take(120))
        }
        ScreenStreamMultiHostBridge.sendHostSignalJson(payload.toString())
    }

    private fun ensureSignalPumpRunning(context: Context) {
        if (!signalPumpRunning.compareAndSet(false, true)) return
        val ctx = context.applicationContext
        signalPumpThread = Thread({
            while (signalPumpRunning.get()) {
                val raw = ScreenStreamMultiHostBridge.pollHostSignalEvent()
                if (raw.isNullOrBlank()) {
                    SystemClock.sleep(25L)
                    continue
                }
                try {
                    handleHostSignalEvent(ctx, JSONObject(raw))
                } catch (_: Throwable) {
                }
            }
        }, "MyServer-HostSigPump").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopSignalPump() {
        signalPumpRunning.set(false)
        try { signalPumpThread?.join(200L) } catch (_: Throwable) {}
        signalPumpThread = null
    }

    private fun handleHostSignalEvent(context: Context, obj: JSONObject) {
        val msgType = obj.optString("type").lowercase()
        val fromDevId = obj.optString("from_device_id", "").trim()
        when (msgType) {
            "audio_demand" -> {
                val active = obj.optBoolean("active", false)
                lastAudioDemand = active
                appendLog("signal", "audio_demand active=$active")
                val mainInst = sessions[MAIN_STREAM_ID]
                if (mainInst != null && mainInst.isRunning()) {
                    mainInst.setServerAudioEnabled(active)
                }
            }
            "app_catalog_request" -> {
                if (fromDevId.isEmpty()) return
                val parentDevId = try {
                    JSONObject(baseHostConfigJson).optString("deviceId", "")
                } catch (_: Throwable) {
                    ""
                }
                val reqId = obj.optString("request_id", "").take(64)
                val includeIcons = obj.optBoolean("include_icons", false)
                val forceRefresh = obj.optBoolean("force_refresh", false)
                val offset = obj.optInt("offset", 0)
                val limit = obj.optInt("limit", if (includeIcons) 10 else 200)
                val pkgs = ArrayList<String>()
                val pkgArr = obj.optJSONArray("packages")
                if (pkgArr != null) {
                    for (i in 0 until minOf(pkgArr.length(), 36)) {
                        val p = pkgArr.optString(i, "").trim()
                        if (p.isNotEmpty()) pkgs.add(p)
                    }
                }
                Thread({
                    val responses = AndroidAppCatalog.buildCatalogResponses(
                        context = context,
                        targetDeviceId = fromDevId,
                        parentHostDeviceId = parentDevId,
                        requestId = reqId,
                        includeIcons = includeIcons,
                        requestedPackages = pkgs,
                        offset = offset,
                        limit = limit,
                        forceRefresh = forceRefresh
                    )
                    for (resp in responses) {
                        ScreenStreamMultiHostBridge.sendHostSignalJson(resp.toString())
                    }
                }, "MyServer-AppCat").apply {
                    isDaemon = true
                    start()
                }
            }
            "virtual_display_request" -> {
                val appPkg = obj.optString("app_package", "").trim()
                val reqStreamId = sanitizeStreamId(obj.optString("stream_id", ""))
                val streamId = if (reqStreamId.isEmpty() || reqStreamId == MAIN_STREAM_ID) {
                    "app_" + appPkg.replace(Regex("[^A-Za-z0-9]"), "").takeLast(18).ifEmpty { "v" }
                } else {
                    reqStreamId
                }
                if (!PrivilegedBridge.isShizukuAuthorized() && !PrivilegedBridge.isRootAvailable()) {
                    emitVirtualDisplayError(
                        fromDevId,
                        streamId,
                        appPkg,
                        "turbo_required",
                        "Multi-window virtual display requires Mode Turbo (Shizuku or Root)."
                    )
                    return
                }
                if (!AndroidAppCatalog.isValidPackageName(appPkg) || appPkg == context.packageName) {
                    emitVirtualDisplayError(
                        fromDevId,
                        streamId,
                        appPkg,
                        "invalid_package",
                        "Invalid or disallowed Android app package."
                    )
                    return
                }
                val appLabel = obj.optString("app_label", "").trim().take(64).ifEmpty {
                    AndroidAppCatalog.listLaunchableApps(context)
                        .firstOrNull { it.packageName == appPkg }?.label
                        ?: appPkg.substringAfterLast('.')
                }
                val baseObj = try {
                    JSONObject(baseHostConfigJson)
                } catch (_: Throwable) {
                    emitVirtualDisplayError(
                        fromDevId,
                        streamId,
                        appPkg,
                        "server_start_failed",
                        "Host config unavailable. Restart Remote Phone host."
                    )
                    return
                }
                val parentDevId = baseObj.optString("deviceId", "")
                val existing = sessions.values.firstOrNull {
                    it.isRunning() && it.spec.displayMode == "virtual" && it.spec.appPackage == appPkg
                }
                if (existing != null) {
                    val safeSid = sanitizeStreamId(existing.streamId)
                    val effHostId = buildEffectiveHostDeviceId(parentDevId, safeSid)
                    val ready = JSONObject().apply {
                        put("type", "virtual_display_ready")
                        put("target_device_id", fromDevId)
                        put("stream_id", existing.streamId)
                        put("host_device_id", effHostId)
                        put("parent_host_device_id", parentDevId)
                        put("app_package", appPkg)
                        put("app_label", existing.spec.appLabel ?: appLabel)
                        put("audio_enabled", existing.spec.audioEnabled)
                    }
                    ScreenStreamMultiHostBridge.sendHostSignalJson(ready.toString())
                    return
                }

                val width = obj.optInt("width", 720).coerceIn(320, 1920)
                val height = obj.optInt("height", 1280).coerceIn(320, 1920)
                val dpi = obj.optInt("dpi", 320).coerceIn(120, 640)
                val audioEnabled = obj.optBoolean("audio_enabled", false)
                val forceStop = obj.optBoolean("force_stop", true)
                val sysDeco = obj.optBoolean("system_decorations", false)
                val desktopMode = obj.optBoolean("desktop_mode", false)
                val imePolicy = obj.optString("ime_policy", "hide")
                val safeVd = appLabel.replace(Regex("[^A-Za-z0-9_-]"), "").take(20).ifEmpty { "MyServerApp" }

                val virtCfg = JSONObject(baseObj.toString()).apply {
                    put("streamId", streamId)
                    put("displayMode", "virtual")
                    put("appPackage", appPkg)
                    put("appLabel", appLabel)
                    put("audioEnabled", audioEnabled)
                    put("requestClientId", fromDevId)
                }
                val started = startAppStream(
                    context = context,
                    streamId = streamId,
                    hostConfigJson = virtCfg.toString(),
                    appPackage = appPkg,
                    appLabel = appLabel,
                    requestClientId = fromDevId,
                    width = width,
                    height = height,
                    dpi = dpi,
                    audioEnabled = audioEnabled,
                    forceStop = forceStop,
                    systemDecorations = sysDeco,
                    desktopMode = desktopMode,
                    imePolicy = imePolicy,
                    vdName = safeVd
                )
                if (!started) {
                    val errText = lastError.ifEmpty { "Failed to start virtual display." }
                    emitVirtualDisplayError(
                        fromDevId,
                        streamId,
                        appPkg,
                        classifyStartError(errText),
                        errText
                    )
                }
            }
            "virtual_display_close" -> {
                val reqStreamId = sanitizeStreamId(obj.optString("stream_id", ""))
                val reqPkg = obj.optString("app_package", "").trim()
                val targetInst = when {
                    reqStreamId.isNotEmpty() && reqStreamId != MAIN_STREAM_ID -> sessions[reqStreamId]
                    reqPkg.isNotEmpty() -> sessions.values.firstOrNull {
                        it.spec.displayMode == "virtual" && it.spec.appPackage == reqPkg
                    }
                    else -> null
                }
                if (targetInst != null && targetInst.streamId != MAIN_STREAM_ID) {
                    val clientToNotify = targetInst.spec.requestClientId ?: fromDevId
                    val pkg = targetInst.spec.appPackage.orEmpty()
                    val sid = targetInst.streamId
                    stopStream(sid)
                    emitVirtualDisplayClosed(clientToNotify, sid, pkg, obj.optString("reason", "viewer_closed"))
                }
            }
            "virtual_stop_self" -> {
                val reqStreamId = sanitizeStreamId(obj.optString("stream_id", ""))
                if (reqStreamId.isNotEmpty() && reqStreamId != MAIN_STREAM_ID) {
                    val inst = sessions[reqStreamId]
                    val clientToNotify = inst?.spec?.requestClientId.orEmpty()
                    val pkg = inst?.spec?.appPackage.orEmpty()
                    stopStream(reqStreamId)
                    if (clientToNotify.isNotEmpty()) {
                        emitVirtualDisplayClosed(clientToNotify, reqStreamId, pkg, obj.optString("reason", "viewer_closed"))
                    }
                }
            }
        }
    }

    private fun buildEffectiveHostDeviceId(baseDeviceId: String, streamId: String): String {
        val sid = sanitizeStreamId(streamId)
        if (sid.isEmpty() || sid == MAIN_STREAM_ID) return baseDeviceId.trim().take(80)
        val suffix = "_s_$sid"
        val maxBase = (80 - suffix.length).coerceAtLeast(0)
        return baseDeviceId.trim().take(maxBase) + suffix
    }

    fun startAppStream(
        context: Context,
        streamId: String,
        hostConfigJson: String,
        appPackage: String,
        appLabel: String? = null,
        requestClientId: String? = null,
        width: Int = 720,
        height: Int = 1280,
        dpi: Int = 320,
        audioEnabled: Boolean = false,
        forceStop: Boolean = true,
        systemDecorations: Boolean = false,
        desktopMode: Boolean = false,
        imePolicy: String = "hide",
        vdName: String = "MyServerApp"
    ): Boolean {
        val safeId = sanitizeStreamId(streamId)
        if (safeId.isEmpty() || safeId == MAIN_STREAM_ID) {
            lastError = "Invalid virtual stream ID"
            return false
        }
        if (!AndroidAppCatalog.isValidPackageName(appPackage)) {
            lastError = "Invalid Android app package"
            return false
        }
        return startStream(
            context = context,
            hostConfigJson = hostConfigJson,
            spec = StreamLaunchSpec(
                streamId = safeId,
                displayMode = "virtual",
                appPackage = appPackage,
                appLabel = appLabel,
                requestClientId = requestClientId,
                width = width,
                height = height,
                dpi = dpi,
                audioEnabled = audioEnabled,
                forceStop = forceStop,
                systemDecorations = systemDecorations,
                desktopMode = desktopMode,
                imePolicy = imePolicy,
                vdName = vdName
            )
        )
    }

    fun startStream(context: Context, hostConfigJson: String, spec: StreamLaunchSpec): Boolean {
        val existing = sessions[spec.streamId]
        if (existing != null && existing.isRunning()) {
            return true
        }
        if (activeCount() >= MAX_CONCURRENT_STREAMS) {
            lastError = "Maximum $MAX_CONCURRENT_STREAMS concurrent screens reached"
            notifyStateChanged()
            return false
        }
        val execMode = currentPreferredExecMode(context)
        if (execMode != PrivilegedBridge.MODE_SHIZUKU && execMode != PrivilegedBridge.MODE_ROOT) {
            lastError = "Shizuku or Root required for Turbo mode"
            return false
        }
        val serverPath = extractAndVerifyServerJar(context, execMode) ?: return false
        if (spec.streamId == MAIN_STREAM_ID && activeCount() == 0) {
            PrivilegedBridge.runShellCommand(execMode, "pkill -f '[c]om.genymobile.scrcpy.Server' || true")
        }
        appContext = context.applicationContext
        lastError = ""
        lastStopReason = ""

        val instance = ScrcpyHostInstance(
            streamId = spec.streamId,
            spec = spec,
            onTerminated = { endedId, endedInst ->
                val removed = sessions.remove(endedId, endedInst)
                val ctx = appContext
                val canAutoRetry = removed &&
                    endedId == MAIN_STREAM_ID &&
                    endedInst.shouldRetryWithoutUhid &&
                    (endedInst.lastStopReason == "video_stream_closed" || endedInst.lastStopReason == "scrcpy_proc_exit") &&
                    ctx != null &&
                    uhidRetriedThisStart.compareAndSet(false, true)
                if (canAutoRetry && ctx != null) {
                    lastError = ""
                    lastStopReason = ""
                    val retryCfg = baseHostConfigJson
                    val canUpgradeToRoot =
                        endedInst.activeMode == PrivilegedBridge.MODE_SHIZUKU &&
                            PrivilegedBridge.isRootAvailable() &&
                            !isUhidDisabledForDevice(ctx, PrivilegedBridge.MODE_ROOT)
                    Thread({
                        SystemClock.sleep(150L)
                        if (sessions[MAIN_STREAM_ID] == null && lastStopReason != "manual_stop") {
                            val ok = startStream(
                                context = ctx,
                                hostConfigJson = retryCfg,
                                spec = StreamLaunchSpec(
                                    streamId = MAIN_STREAM_ID,
                                    displayMode = "main",
                                    audioEnabled = true,
                                    skipUhidRetry = !canUpgradeToRoot
                                )
                            )
                            if (ok) {
                                ensureSignalPumpRunning(ctx)
                            }
                        }
                    }, "MyServer-UhidRetry").apply {
                        isDaemon = true
                        start()
                    }
                    return@ScrcpyHostInstance
                }
                if (endedId == MAIN_STREAM_ID) {
                    lastAudioDemand = false
                    if (endedInst.lastError.isNotEmpty()) {
                        lastError = endedInst.lastError
                    }
                    if (removed && endedInst.lastStopReason.isNotEmpty()) {
                        lastStopReason = endedInst.lastStopReason
                    }
                }
                if (activeCount() == 0 && ctx != null) {
                    lastAudioDemand = false
                    appContext = null
                    stopSignalPump()
                    TurboScreenHostService.stop(ctx)
                } else if (ctx != null) {
                    TurboScreenHostService.refresh(ctx)
                }
            },
            onChange = {
                appContext?.let { TurboScreenHostService.refresh(it) }
                notifyStateChanged()
            },
            onStartupFailure = { failedSpec, errText ->
                val clientId = failedSpec.requestClientId.orEmpty()
                val pkg = failedSpec.appPackage.orEmpty()
                if (clientId.isNotEmpty()) {
                    emitVirtualDisplayError(
                        clientId,
                        failedSpec.streamId,
                        pkg,
                        classifyStartError(errText),
                        errText
                    )
                }
            }
        )
        sessions[spec.streamId] = instance
        appContext?.let { TurboScreenHostService.start(it) }

        val started = instance.start(context, execMode, serverPath, hostConfigJson)
        if (!started) {
            sessions.remove(spec.streamId, instance)
            lastError = instance.lastError
            lastStopReason = "start_failed"
            val ctx = appContext
            if (activeCount() == 0 && ctx != null) {
                appContext = null
                TurboScreenHostService.stop(ctx)
            }
            notifyStateChanged()
            return false
        }
        notifyStateChanged()
        return true
    }

    fun setPrivacyPaused(streamId: String, paused: Boolean) {
        val inst = sessions[streamId] ?: return
        inst.setPrivacyPaused(paused)
        if (streamId == MAIN_STREAM_ID) {
            ScreenStreamHostBridge.setPrivacyPaused(paused)
        } else {
            ScreenStreamMultiHostBridge.setStreamPrivacyPaused(streamId, paused)
        }
        appContext?.let { TurboScreenHostService.refresh(it) }
        notifyStateChanged()
    }

    fun setPrivacyPausedAll(paused: Boolean) {
        for ((id, inst) in sessions) {
            inst.setPrivacyPaused(paused)
            if (id == MAIN_STREAM_ID) {
                ScreenStreamHostBridge.setPrivacyPaused(paused)
            } else {
                ScreenStreamMultiHostBridge.setStreamPrivacyPaused(id, paused)
            }
        }
        appContext?.let { TurboScreenHostService.refresh(it) }
        notifyStateChanged()
    }

    fun stopStream(streamId: String, fromService: Boolean = false, reason: String = "manual_stop") {
        val inst = sessions.remove(streamId)
        if (streamId == MAIN_STREAM_ID) {
            lastStopReason = reason
            lastAudioDemand = false
        }
        inst?.stop(reason)
        if (!fromService && activeCount() == 0) {
            lastAudioDemand = false
            stopSignalPump()
            val ctx = appContext
            appContext = null
            if (ctx != null) {
                TurboScreenHostService.stop(ctx)
            }
        }
        notifyStateChanged()
    }

    fun stopAll(fromService: Boolean = false, reason: String = "manual_stop") {
        lastStopReason = reason
        lastAudioDemand = false
        stopSignalPump()
        val ctx = appContext
        if (fromService) {
            appContext = null
        }
        val all = sessions.values.toList()
        sessions.clear()
        for (inst in all) {
            inst.stop(reason)
        }
        ScreenStreamMultiHostBridge.stopAllHostStreams()
        appContext = null
        if (!fromService && ctx != null) {
            TurboScreenHostService.stop(ctx)
        }
        notifyStateChanged()
    }

    fun getStatusJson(): String {
        val arr = JSONArray()
        for (inst in sessions.values) {
            arr.put(inst.toStatusJson())
        }
        return arr.toString()
    }

    private fun notifyStateChanged() {
        try { onStateChanged?.invoke() } catch (_: Throwable) {}
    }

    internal fun scancodeToHidModBit(scancode: Int, extended: Boolean): Int {
        return when {
            !extended && scancode == 0x1D -> 1 shl 0
            !extended && scancode == 0x2A -> 1 shl 1
            !extended && scancode == 0x38 -> 1 shl 2
            extended && scancode == 0x5B -> 1 shl 3
            extended && scancode == 0x1D -> 1 shl 4
            !extended && scancode == 0x36 -> 1 shl 5
            extended && scancode == 0x38 -> 1 shl 6
            extended && scancode == 0x5C -> 1 shl 7
            else -> 0
        }
    }

    internal fun mapScancodeToHidUsage(scancode: Int, extended: Boolean): Int {
        if (extended) {
            return when (scancode) {
                0x1C -> 0x58
                0x35 -> 0x54
                0x37 -> 0x46
                0x45 -> 0x48
                0x47 -> 0x4A
                0x48 -> 0x52
                0x49 -> 0x4B
                0x4B -> 0x50
                0x4D -> 0x4F
                0x4F -> 0x4D
                0x50 -> 0x51
                0x51 -> 0x4E
                0x52 -> 0x49
                0x53 -> 0x4C
                0x5D -> 0x65
                else -> 0
            }
        }
        return when (scancode) {
            0x01 -> 0x29
            0x02 -> 0x1E
            0x03 -> 0x1F
            0x04 -> 0x20
            0x05 -> 0x21
            0x06 -> 0x22
            0x07 -> 0x23
            0x08 -> 0x24
            0x09 -> 0x25
            0x0A -> 0x26
            0x0B -> 0x27
            0x0C -> 0x2D
            0x0D -> 0x2E
            0x0E -> 0x2A
            0x0F -> 0x2B
            0x10 -> 0x14
            0x11 -> 0x1A
            0x12 -> 0x08
            0x13 -> 0x15
            0x14 -> 0x17
            0x15 -> 0x1C
            0x16 -> 0x18
            0x17 -> 0x0C
            0x18 -> 0x12
            0x19 -> 0x13
            0x1A -> 0x2F
            0x1B -> 0x30
            0x1C -> 0x28
            0x1E -> 0x04
            0x1F -> 0x16
            0x20 -> 0x07
            0x21 -> 0x09
            0x22 -> 0x0A
            0x23 -> 0x0B
            0x24 -> 0x0D
            0x25 -> 0x0E
            0x26 -> 0x0F
            0x27 -> 0x33
            0x28 -> 0x34
            0x29 -> 0x35
            0x2B -> 0x31
            0x2C -> 0x1D
            0x2D -> 0x1B
            0x2E -> 0x06
            0x2F -> 0x19
            0x30 -> 0x05
            0x31 -> 0x11
            0x32 -> 0x10
            0x33 -> 0x36
            0x34 -> 0x37
            0x35 -> 0x38
            0x37 -> 0x55
            0x39 -> 0x2C
            0x3A -> 0x39
            0x3B -> 0x3A
            0x3C -> 0x3B
            0x3D -> 0x3C
            0x3E -> 0x3D
            0x3F -> 0x3E
            0x40 -> 0x3F
            0x41 -> 0x40
            0x42 -> 0x41
            0x43 -> 0x42
            0x44 -> 0x43
            0x45 -> 0x53
            0x46 -> 0x47
            0x47 -> 0x5F
            0x48 -> 0x60
            0x49 -> 0x61
            0x4A -> 0x56
            0x4B -> 0x5C
            0x4C -> 0x5D
            0x4D -> 0x5E
            0x4E -> 0x57
            0x4F -> 0x59
            0x50 -> 0x5A
            0x51 -> 0x5B
            0x52 -> 0x62
            0x53 -> 0x63
            0x57 -> 0x44
            0x58 -> 0x45
            else -> 0
        }
    }

    internal fun mapScancodeToAndroidKeyCode(scancode: Int, extended: Boolean): Int {
        if (extended) {
            return when (scancode) {
                0x1C -> android.view.KeyEvent.KEYCODE_NUMPAD_ENTER
                0x35 -> android.view.KeyEvent.KEYCODE_NUMPAD_DIVIDE
                0x37 -> android.view.KeyEvent.KEYCODE_SYSRQ
                0x45 -> android.view.KeyEvent.KEYCODE_BREAK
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
                0x5B -> android.view.KeyEvent.KEYCODE_META_LEFT
                0x5C -> android.view.KeyEvent.KEYCODE_META_RIGHT
                0x5D -> android.view.KeyEvent.KEYCODE_MENU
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
            0x37 -> android.view.KeyEvent.KEYCODE_NUMPAD_MULTIPLY
            0x38 -> android.view.KeyEvent.KEYCODE_ALT_LEFT
            0x39 -> android.view.KeyEvent.KEYCODE_SPACE
            0x3A -> android.view.KeyEvent.KEYCODE_CAPS_LOCK
            0x3B -> android.view.KeyEvent.KEYCODE_F1
            0x3C -> android.view.KeyEvent.KEYCODE_F2
            0x3D -> android.view.KeyEvent.KEYCODE_F3
            0x3E -> android.view.KeyEvent.KEYCODE_F4
            0x3F -> android.view.KeyEvent.KEYCODE_F5
            0x40 -> android.view.KeyEvent.KEYCODE_F6
            0x41 -> android.view.KeyEvent.KEYCODE_F7
            0x42 -> android.view.KeyEvent.KEYCODE_F8
            0x43 -> android.view.KeyEvent.KEYCODE_F9
            0x44 -> android.view.KeyEvent.KEYCODE_F10
            0x45 -> android.view.KeyEvent.KEYCODE_NUM_LOCK
            0x46 -> android.view.KeyEvent.KEYCODE_SCROLL_LOCK
            0x47 -> android.view.KeyEvent.KEYCODE_NUMPAD_7
            0x48 -> android.view.KeyEvent.KEYCODE_NUMPAD_8
            0x49 -> android.view.KeyEvent.KEYCODE_NUMPAD_9
            0x4A -> android.view.KeyEvent.KEYCODE_NUMPAD_SUBTRACT
            0x4B -> android.view.KeyEvent.KEYCODE_NUMPAD_4
            0x4C -> android.view.KeyEvent.KEYCODE_NUMPAD_5
            0x4D -> android.view.KeyEvent.KEYCODE_NUMPAD_6
            0x4E -> android.view.KeyEvent.KEYCODE_NUMPAD_ADD
            0x4F -> android.view.KeyEvent.KEYCODE_NUMPAD_1
            0x50 -> android.view.KeyEvent.KEYCODE_NUMPAD_2
            0x51 -> android.view.KeyEvent.KEYCODE_NUMPAD_3
            0x52 -> android.view.KeyEvent.KEYCODE_NUMPAD_0
            0x53 -> android.view.KeyEvent.KEYCODE_NUMPAD_DOT
            0x57 -> android.view.KeyEvent.KEYCODE_F11
            0x58 -> android.view.KeyEvent.KEYCODE_F12
            else -> -1
        }
    }
}

/**
 * Backward-compatible facade for the primary `"main"` Turbo Mode screen host.
 */
object ScrcpyShizukuHost {
    const val SCRCPY_VERSION = "5.2"
    const val SCRCPY_ASSET_NAME = "scrcpy-server"
    const val SCRCPY_SERVER_SHA256 = "24c077cb675b72adfa759e9d46a561585201a999fba172e196de85c71aae7e56"

    var onStateChanged: (() -> Unit)?
        get() = ScrcpySessionManager.onStateChanged
        set(value) { ScrcpySessionManager.onStateChanged = value }

    val activeMode: String
        get() = ScrcpySessionManager.getInstance(ScrcpySessionManager.MAIN_STREAM_ID)?.activeMode ?: "none"

    val activeScid: String
        get() = ScrcpySessionManager.getInstance(ScrcpySessionManager.MAIN_STREAM_ID)?.activeScid ?: ""

    val keyboardMode: String
        get() = ScrcpySessionManager.getInstance(ScrcpySessionManager.MAIN_STREAM_ID)?.keyboardMode ?: "idle"

    val audioStatus: String
        get() = ScrcpySessionManager.getInstance(ScrcpySessionManager.MAIN_STREAM_ID)?.audioStatus ?: "idle"

    val controlStatus: String
        get() = ScrcpySessionManager.getInstance(ScrcpySessionManager.MAIN_STREAM_ID)?.controlStatus ?: "idle"

    val audioError: String
        get() = ScrcpySessionManager.getInstance(ScrcpySessionManager.MAIN_STREAM_ID)?.audioError ?: ""

    val controlError: String
        get() = ScrcpySessionManager.getInstance(ScrcpySessionManager.MAIN_STREAM_ID)?.controlError ?: ""

    val lastError: String
        get() = ScrcpySessionManager.getInstance(ScrcpySessionManager.MAIN_STREAM_ID)?.lastError
            ?.ifEmpty { ScrcpySessionManager.lastError } ?: ScrcpySessionManager.lastError

    val lastStopReason: String
        get() = ScrcpySessionManager.lastStopReason.ifEmpty {
            ScrcpySessionManager.getInstance(ScrcpySessionManager.MAIN_STREAM_ID)?.lastStopReason.orEmpty()
        }

    val isPrivacyPaused: Boolean
        get() = ScrcpySessionManager.getInstance(ScrcpySessionManager.MAIN_STREAM_ID)?.isPrivacyPaused ?: false

    val isPhysicalScreenOff: Boolean
        get() = ScrcpySessionManager.anyPhysicalScreenOff()

    fun isTurboAvailable(): Boolean {
        return PrivilegedBridge.isShizukuAuthorized() || PrivilegedBridge.isRootAvailable()
    }

    fun isRunning(): Boolean = ScrcpySessionManager.getInstance(ScrcpySessionManager.MAIN_STREAM_ID)?.isRunning() ?: false

    fun setPrivacyPaused(paused: Boolean) {
        ScrcpySessionManager.setPrivacyPaused(ScrcpySessionManager.MAIN_STREAM_ID, paused)
    }

    fun start(context: Context, hostConfigJson: String): Boolean {
        return ScrcpySessionManager.startMain(context, hostConfigJson)
    }

    fun stop(fromService: Boolean = false) {
        ScrcpySessionManager.stopStream(ScrcpySessionManager.MAIN_STREAM_ID, fromService = fromService)
    }
}
