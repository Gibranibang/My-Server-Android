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
    private const val SOCKET_NAME = "myserver_scrcpy_stream"

    private val running = AtomicBoolean(false)
    private var serverProc: Process? = null
    private var videoSocket: LocalSocket? = null
    private var audioSocket: LocalSocket? = null
    private var controlSocket: LocalSocket? = null
    private var controlOut: DataOutputStream? = null
    private var readerThread: Thread? = null
    private var audioThread: Thread? = null
    private var inputThread: Thread? = null

    @Volatile
    var onStateChanged: (() -> Unit)? = null

    @Volatile
    var activeMode: String = "none"
        private set

    @Volatile
    var lastError: String = ""
        private set

    fun isTurboAvailable(): Boolean {
        return PrivilegedBridge.isShizukuAuthorized() || PrivilegedBridge.isRootAvailable()
    }

    fun isRunning(): Boolean = running.get()

    private fun extractAndVerifyServerJar(context: Context): File? {
        return try {
            val outFile = File(context.codeCacheDir, "scrcpy-server-v$SCRCPY_VERSION.jar")
            context.assets.open(SCRCPY_ASSET_NAME).use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output)
                }
            }
            val digest = MessageDigest.getInstance("SHA-256")
            outFile.inputStream().use { stream ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualHex.equals(SCRCPY_SERVER_SHA256, ignoreCase = true)) {
                outFile.delete()
                lastError = "scrcpy-server SHA-256 mismatch"
                return null
            }
            try {
                outFile.setReadable(true, false)
            } catch (_: Throwable) {
            }
            outFile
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
        val jarFile = extractAndVerifyServerJar(context) ?: return false
        val serverPath = jarFile.absolutePath

        if (!ScreenStreamHostBridge.startHost(hostConfigJson)) {
            lastError = "Rust host engine failed to start"
            return false
        }
        lastError = ""

        val cmd = buildString {
            append("CLASSPATH=").append(serverPath)
            append(" app_process / com.genymobile.scrcpy.Server ").append(SCRCPY_VERSION)
            append(" tunnel_forward=true")
            append(" audio=true")
            append(" audio_codec=opus")
            append(" video_codec=h264")
            append(" max_size=1280")
            append(" max_fps=60")
            append(" video_bit_rate=8000000")
            append(" control=true")
            append(" cleanup=true")
            append(" send_device_meta=false")
            append(" send_frame_meta=true")
            append(" send_dummy_byte=true")
            append(" scid=00001337")
        }

        running.set(true)
        activeMode = execMode
        try { onStateChanged?.invoke() } catch (_: Throwable) {}

        val proc = PrivilegedBridge.spawnPrivilegedProcess(execMode, cmd)
        if (proc == null) {
            lastError = "Failed to spawn scrcpy-server via $execMode"
            running.set(false)
            activeMode = "none"
            ScreenStreamHostBridge.stopHost()
            try { onStateChanged?.invoke() } catch (_: Throwable) {}
            return false
        }
        serverProc = proc

        Thread({
            try {
                val errOut = proc.errorStream.bufferedReader().readText().trim()
                val code = proc.waitFor()
                if (running.get()) {
                    lastError = if (errOut.isNotEmpty()) {
                        errOut.lineSequence().lastOrNull()?.take(180) ?: "scrcpy-server exited ($code)"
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
            connectAndPumpVideo()
        }, "MyServer-ScrcpyStream").apply {
            isDaemon = true
            start()
        }

        return true
    }

    private fun connectAndPumpVideo() {
        var connected = false
        for (attempt in 0 until 40) {
            if (!running.get()) return
            try {
                val vs = LocalSocket()
                vs.connect(LocalSocketAddress("scrcpy_00001337", LocalSocketAddress.Namespace.ABSTRACT))
                videoSocket = vs
                connected = true
                break
            } catch (_: Throwable) {
                SystemClock.sleep(100L)
            }
        }
        if (!connected) {
            if (lastError.isEmpty()) lastError = "scrcpy-server LocalSocket timed out"
            stop()
            return
        }

        try {
            val vs = videoSocket ?: return
            val dis = DataInputStream(vs.inputStream)
            // Dummy byte sent on the first socket (videoSocket) when send_dummy_byte=true
            dis.readByte()

            // scrcpy-server tunnel_forward socket order with audio=true & control=true:
            // 1) videoSocket  2) audioSocket  3) controlSocket
            try {
                val asock = LocalSocket()
                asock.connect(LocalSocketAddress("scrcpy_00001337", LocalSocketAddress.Namespace.ABSTRACT))
                audioSocket = asock
                startAudioPump(asock)
            } catch (_: Throwable) {
            }
            try {
                val cs = LocalSocket()
                cs.connect(LocalSocketAddress("scrcpy_00001337", LocalSocketAddress.Namespace.ABSTRACT))
                controlSocket = cs
                controlOut = DataOutputStream(cs.outputStream)
                startControlPump()
            } catch (_: Throwable) {
            }

            // Read video stream header (codec_id u32 + width u32 + height u32)
            dis.readInt()
            dis.readInt()
            dis.readInt()

            while (running.get()) {
                val ptsAndFlags = dis.readLong()
                val packetLen = dis.readInt()
                if (packetLen <= 0 || packetLen > 4 * 1024 * 1024) continue
                val data = ByteArray(packetLen)
                dis.readFully(data)
                val isConfig = (ptsAndFlags and (1L shl 63)) != 0L
                val isKey = (ptsAndFlags and (1L shl 62)) != 0L
                ScreenStreamHostBridge.pushVideoFrame(data, isKey || isConfig)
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
                // Audio header: codec_id u32
                adis.readInt()
                while (running.get()) {
                    adis.readLong() // ptsAndFlags
                    val len = adis.readInt()
                    if (len <= 0 || len > 512 * 1024) continue
                    val data = ByteArray(len)
                    adis.readFully(data)
                    ScreenStreamHostBridge.pushAudioPacket(data)
                }
            } catch (_: Throwable) {
            }
        }, "MyServer-ScrcpyAudio").apply {
            isDaemon = true
            start()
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

    fun stop() {
        if (!running.getAndSet(false)) return
        activeMode = "none"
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
        try { onStateChanged?.invoke() } catch (_: Throwable) {}
        try {
            readerThread?.join(200L)
            audioThread?.join(200L)
            inputThread?.join(200L)
        } catch (_: Throwable) {
        }
    }
}
