package com.algithaproject.myserver.android

import android.Manifest
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.content.ContextCompat
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.ShizukuRemoteProcess
import rikka.shizuku.SystemServiceHelper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Privileged bridge supporting Root (su) and Shizuku (13.1.5) for:
 * 1. Granting WRITE_SECURE_SETTINGS, SYSTEM_ALERT_WINDOW, and READ_CLIPBOARD in 1 tap.
 * 2. Toggling ClipboardAccessibilityService ON/OFF directly without opening Android Settings.
 * 3. Reading system clipboard directly via ShizukuBinderWrapper without Accessibility Service.
 */
object PrivilegedBridge {
    private const val PREFS_NAME = "myserver_clip_sync"
    private const val KEY_PRIV_MODE = "privileged_mode"
    private const val KEY_SURVIVAL_GRANTS_V2 = "survival_grants_v2_applied"
    private const val REQ_SHIZUKU = 4142

    const val MODE_STANDARD = "standard"
    const val MODE_SHIZUKU = "shizuku"
    const val MODE_ROOT = "root"

    fun getPrivilegedMode(context: Context): String {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PRIV_MODE, MODE_STANDARD) ?: MODE_STANDARD
        return when (raw) {
            MODE_SHIZUKU, MODE_ROOT -> raw
            else -> MODE_STANDARD
        }
    }

    fun setPrivilegedMode(context: Context, mode: String) {
        val clean = when (mode.trim().lowercase()) {
            MODE_SHIZUKU -> MODE_SHIZUKU
            MODE_ROOT -> MODE_ROOT
            else -> MODE_STANDARD
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_PRIV_MODE, clean)
            .apply()
    }

    fun hasWriteSecureSettings(context: Context): Boolean {
        return try {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun isShizukuRunning(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun isShizukuAuthorized(): Boolean {
        return try {
            isShizukuRunning() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestShizukuPermission(onResult: (Boolean) -> Unit) {
        if (!isShizukuRunning()) {
            onResult(false)
            return
        }
        try {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                onResult(true)
                return
            }
            val listener = object : Shizuku.OnRequestPermissionResultListener {
                override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                    if (requestCode != REQ_SHIZUKU) return
                    try { Shizuku.removeRequestPermissionResultListener(this) } catch (_: Throwable) {}
                    onResult(grantResult == PackageManager.PERMISSION_GRANTED)
                }
            }
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(REQ_SHIZUKU)
        } catch (_: Throwable) {
            onResult(false)
        }
    }

    fun isRootAvailable(): Boolean {
        var proc: Process? = null
        return try {
            proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            val finished = proc.waitFor(2500L, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
                proc.exitValue() == 0 && out.contains("uid=0")
            }
        } catch (_: Throwable) {
            false
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }

    fun runShellCommand(mode: String, cmd: String): Boolean {
        return when (mode) {
            MODE_ROOT -> runRootCommand(cmd)
            MODE_SHIZUKU -> runShizukuCommand(cmd)
            else -> false
        }
    }

    /**
     * Resolves the numeric owning GID of `/dev/uhid` (e.g. 3011 on AOSP).
     * Needed for root mode because `scrcpy-server` calls `Os.setuid(2000)` on startup
     * and loses root DAC access to `/dev/uhid` (`uhid:uhid 0660`) unless launched with
     * supplementary group `uhid`.
     */
    fun resolveUhidGid(mode: String): Int? {
        val out = runShellCommandOutput(mode, "stat -c '%g' /dev/uhid 2>/dev/null || id -g uhid 2>/dev/null") ?: return null
        val token = out.trim().lineSequence().firstOrNull()?.trim().orEmpty()
        val gid = token.toIntOrNull() ?: return null
        return if (gid > 0) gid else null
    }

    /**
     * Verifies `su` accepts numeric `-g 0 -G ...` flags and preserves `<gid>` in `groups`
     * (KernelSU `su.rs` parses `-g`/`-G` strictly as `u32`). Returns the verified group list
     * preserving standard Android groups (shell/audio/input/log/inet/graphics/readproc) alongside
     * `uhid`, or empty list if unsupported.
     */
    fun resolveRootSuppGroups(uhidGid: Int): List<Int> {
        if (uhidGid <= 0) return emptyList()
        val fullCandidates = linkedSetOf(0, 1003, 1004, 1005, 1007, 1015, 2000, 3003, 3009, uhidGid).toList()
        if (verifyRootSuppGroups(fullCandidates, uhidGid)) return fullCandidates
        val minimal = linkedSetOf(0, 1005, 2000, uhidGid).toList()
        if (verifyRootSuppGroups(minimal, uhidGid)) return minimal
        val bare = linkedSetOf(0, uhidGid).toList()
        if (verifyRootSuppGroups(bare, uhidGid)) return bare
        return emptyList()
    }

    fun supportsRootSuppGroup(gid: Int): Boolean {
        return resolveRootSuppGroups(gid).contains(gid)
    }

    private fun verifyRootSuppGroups(groups: List<Int>, requiredGid: Int): Boolean {
        if (requiredGid <= 0 || groups.isEmpty()) return false
        var proc: Process? = null
        return try {
            val args = ArrayList<String>(3 + groups.size * 2 + 2)
            args.add("su")
            args.add("-g")
            args.add("0")
            for (g in groups) {
                args.add("-G")
                args.add(g.toString())
            }
            args.add("-c")
            args.add("id -G")
            proc = Runtime.getRuntime().exec(args.toTypedArray())
            drainStreamAsync(proc.errorStream, "MyServer-RootGrpErr")
            val outRef = java.util.concurrent.atomic.AtomicReference("")
            val p = proc
            val reader = Thread({
                try {
                    outRef.set(BufferedReader(InputStreamReader(p.inputStream)).use { it.readText() })
                } catch (_: Throwable) {
                }
            }, "MyServer-RootGrpOut").apply {
                isDaemon = true
                start()
            }
            val finished = p.waitFor(3000L, TimeUnit.MILLISECONDS)
            if (!finished) {
                p.destroyForcibly()
                reader.interrupt()
                false
            } else {
                reader.join(500L)
                val target = requiredGid.toString()
                p.exitValue() == 0 && outRef.get().trim().split(Regex("\\s+")).contains(target)
            }
        } catch (_: Throwable) {
            false
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }

    /**
     * Spawns a long-running privileged daemon (such as scrcpy-server) WITHOUT a 5-second timeout.
     * Caller owns the returned Process and must call destroyForcibly() when stopping.
     * When `mode == MODE_ROOT` and `suppGroupGids` (or `suppGroupGid`) is supplied, preserves
     * primary GID 0 while keeping Android supplementary groups + `uhid` (survives `Os.setuid(2000)`).
     */
    fun spawnPrivilegedProcess(
        mode: String,
        cmd: String,
        suppGroupGid: Int? = null,
        suppGroupGids: List<Int>? = null
    ): Process? {
        return when (mode) {
            MODE_ROOT -> try {
                val gids = when {
                    !suppGroupGids.isNullOrEmpty() -> suppGroupGids.filter { it >= 0 }.distinct()
                    suppGroupGid != null && suppGroupGid > 0 -> listOf(0, suppGroupGid).distinct()
                    else -> emptyList()
                }
                val args = if (gids.isNotEmpty()) {
                    ArrayList<String>(3 + gids.size * 2 + 2).apply {
                        add("su")
                        add("-g")
                        add("0")
                        for (g in gids) {
                            add("-G")
                            add(g.toString())
                        }
                        add("-c")
                        add(cmd)
                    }.toTypedArray()
                } else {
                    arrayOf("su", "-c", cmd)
                }
                Runtime.getRuntime().exec(args)
            } catch (_: Throwable) {
                null
            }
            MODE_SHIZUKU -> {
                if (!isShizukuAuthorized()) return null
                try {
                    val method = Shizuku::class.java.getDeclaredMethod(
                        "newProcess",
                        Array<String>::class.java,
                        Array<String>::class.java,
                        String::class.java
                    )
                    method.isAccessible = true
                    method.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? Process
                } catch (_: Throwable) {
                    null
                }
            }
            else -> null
        }
    }

    private fun drainStreamAsync(stream: java.io.InputStream?, threadName: String) {
        if (stream == null) return
        Thread({
            try {
                stream.use { input ->
                    val buf = ByteArray(1024)
                    while (input.read(buf) != -1) {
                        // Drain pipe so subprocess never blocks on full stdout/stderr buffer.
                    }
                }
            } catch (_: Throwable) {
            }
        }, threadName).apply {
            isDaemon = true
            start()
        }
    }

    fun runShellCommandOutput(mode: String, cmd: String): String? {
        return when (mode) {
            MODE_ROOT -> {
                var proc: Process? = null
                try {
                    proc = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
                    drainStreamAsync(proc.errorStream, "MyServer-RootErr")
                    val outRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
                    val p = proc
                    val reader = Thread({
                        try {
                            outRef.set(BufferedReader(InputStreamReader(p.inputStream)).use { it.readText() })
                        } catch (_: Throwable) {
                        }
                    }, "MyServer-RootOut").apply {
                        isDaemon = true
                        start()
                    }
                    val finished = p.waitFor(3000L, TimeUnit.MILLISECONDS)
                    if (!finished) {
                        p.destroyForcibly()
                        reader.interrupt()
                        null
                    } else {
                        reader.join(1000L)
                        outRef.get()
                    }
                } catch (_: Throwable) {
                    null
                } finally {
                    try { proc?.destroy() } catch (_: Throwable) {}
                }
            }
            MODE_SHIZUKU -> {
                if (!isShizukuAuthorized()) return null
                var proc: ShizukuRemoteProcess? = null
                try {
                    val method = Shizuku::class.java.getDeclaredMethod(
                        "newProcess",
                        Array<String>::class.java,
                        Array<String>::class.java,
                        String::class.java
                    )
                    method.isAccessible = true
                    val p = method.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? ShizukuRemoteProcess
                        ?: return null
                    proc = p
                    drainStreamAsync(p.errorStream, "MyServer-ShizukuErr")
                    val outRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
                    val reader = Thread({
                        try {
                            outRef.set(BufferedReader(InputStreamReader(p.inputStream)).use { it.readText() })
                        } catch (_: Throwable) {
                        }
                    }, "MyServer-ShizukuOut").apply {
                        isDaemon = true
                        start()
                    }
                    val finished = p.waitFor(5000L, TimeUnit.MILLISECONDS)
                    if (!finished) {
                        p.destroyForcibly()
                        reader.interrupt()
                        null
                    } else {
                        reader.join(1000L)
                        outRef.get()
                    }
                } catch (_: Throwable) {
                    null
                } finally {
                    try { proc?.destroy() } catch (_: Throwable) {}
                }
            }
            else -> null
        }
    }

    fun getForegroundPackage(context: Context): String? {
        val prefMode = getPrivilegedMode(context)
        val execMode = when {
            prefMode == MODE_ROOT -> MODE_ROOT
            prefMode == MODE_SHIZUKU && isShizukuAuthorized() -> MODE_SHIZUKU
            isShizukuAuthorized() -> MODE_SHIZUKU
            isRootAvailable() -> MODE_ROOT
            else -> return null
        }
        val regex = Regex("([a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+)/")
        val out1 = runShellCommandOutput(execMode, "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'")
        val match1 = out1?.let { regex.find(it)?.groupValues?.getOrNull(1) }
        if (!match1.isNullOrBlank()) return match1
        val out2 = runShellCommandOutput(execMode, "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'")
        return out2?.let { regex.find(it)?.groupValues?.getOrNull(1) }
    }

    private fun runRootCommand(cmd: String): Boolean {
        var proc: Process? = null
        return try {
            proc = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            drainStreamAsync(proc.inputStream, "MyServer-RootCmdOut")
            drainStreamAsync(proc.errorStream, "MyServer-RootCmdErr")
            val ok = proc.waitFor(5000L, TimeUnit.MILLISECONDS)
            if (!ok) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        } catch (t: Throwable) {
            ClipboardSyncClient.logDebug("PRIV", "su_err:${t.javaClass.simpleName}")
            false
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }

    private fun runShizukuCommand(cmd: String): Boolean {
        if (!isShizukuAuthorized()) return false
        var proc: ShizukuRemoteProcess? = null
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            proc = method.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? ShizukuRemoteProcess
            if (proc == null) return false
            drainStreamAsync(proc.inputStream, "MyServer-ShizukuCmdOut")
            drainStreamAsync(proc.errorStream, "MyServer-ShizukuCmdErr")
            val finished = proc.waitFor(5000L, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        } catch (t: Throwable) {
            ClipboardSyncClient.logDebug("PRIV", "shizuku_cmd_err:${t.javaClass.simpleName}")
            false
        } finally {
            try { proc?.destroy() } catch (_: Throwable) {}
        }
    }

    fun grantPrivilegedPermissions(context: Context): Boolean {
        val pkg = context.packageName
        val prefMode = getPrivilegedMode(context)
        val execMode = when {
            prefMode == MODE_ROOT -> MODE_ROOT
            prefMode == MODE_SHIZUKU && isShizukuAuthorized() -> MODE_SHIZUKU
            isShizukuAuthorized() -> MODE_SHIZUKU
            isRootAvailable() -> MODE_ROOT
            else -> return false
        }
        val cmds = listOf(
            "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS",
            "appops set $pkg SYSTEM_ALERT_WINDOW allow",
            "appops set $pkg READ_CLIPBOARD allow",
            "appops set $pkg RUN_IN_BACKGROUND allow",
            "appops set $pkg RUN_ANY_IN_BACKGROUND allow",
            "dumpsys deviceidle whitelist +$pkg",
            "appops set $pkg 10021 allow"
        )
        for (c in cmds) {
            runShellCommand(execMode, c)
        }
        val granted = hasWriteSecureSettings(context)
        if (granted || execMode == MODE_ROOT || execMode == MODE_SHIZUKU) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_SURVIVAL_GRANTS_V2, true)
                .apply()
        }
        ClipboardSyncClient.logDebug("PRIV", "grant mode=$execMode secure=$granted")
        return granted
    }

    fun ensureBackgroundSurvivalGrantsOnce(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_SURVIVAL_GRANTS_V2, false)) return
        val prefMode = getPrivilegedMode(context)
        val execMode = when {
            prefMode == MODE_ROOT && isRootAvailable() -> MODE_ROOT
            prefMode == MODE_SHIZUKU && isShizukuAuthorized() -> MODE_SHIZUKU
            else -> return
        }
        val pkg = context.packageName
        val cmds = listOf(
            "appops set $pkg READ_CLIPBOARD allow",
            "appops set $pkg RUN_IN_BACKGROUND allow",
            "appops set $pkg RUN_ANY_IN_BACKGROUND allow",
            "dumpsys deviceidle whitelist +$pkg",
            "appops set $pkg 10021 allow"
        )
        for (c in cmds) {
            runShellCommand(execMode, c)
        }
        prefs.edit().putBoolean(KEY_SURVIVAL_GRANTS_V2, true).apply()
        ClipboardSyncClient.logDebug("PRIV", "survival_grants_v2 mode=$execMode")
    }

    fun setAccessibilityEnabledDirect(context: Context, enabled: Boolean): Boolean {
        if (!hasWriteSecureSettings(context)) return false
        val appCtx = context.applicationContext
        val serviceId = "${appCtx.packageName}/${ClipboardAccessibilityService::class.java.name}"
        return try {
            val existing = Settings.Secure.getString(
                appCtx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            val list = existing.split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals(serviceId, ignoreCase = true) }
                .toMutableList()
            if (enabled) {
                list.add(serviceId)
            }
            val joined = list.joinToString(":")
            Settings.Secure.putString(
                appCtx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                joined
            )
            Settings.Secure.putInt(
                appCtx.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                if (joined.isNotEmpty()) 1 else 0
            )
            ClipboardSyncClient.setProtectedAppActive(false)
            ClipboardSyncClient.setSyncPaused(appCtx, !enabled)
            if (enabled) {
                ClipboardSyncClient.setAutoReenablePending(appCtx, false)
                ClipboardSyncClient.setSawProtectedAfterPause(appCtx, false)
                ClipboardSyncClient.cancelAccessPausedNotification(appCtx)
            } else {
                ClipboardSyncClient.showAccessPausedNotification(appCtx)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                ClipboardAccessTileService.requestTileRefresh(appCtx)
            }
            if (ClipboardSyncService.isRunning) {
                try {
                    appCtx.startService(
                        Intent(appCtx, ClipboardSyncService::class.java).apply {
                            action = ClipboardSyncService.ACTION_REFRESH_NOTIFICATION
                        }
                    )
                } catch (_: Throwable) {
                }
            }
            ClipboardSyncClient.logDebug("PRIV", "direct_a11y enabled=$enabled")
            true
        } catch (t: Throwable) {
            ClipboardSyncClient.logDebug("PRIV", "direct_a11y_err:${t.javaClass.simpleName}")
            false
        }
    }

    fun rebindAccessibilityServiceQuiet(context: Context): Boolean {
        if (!hasWriteSecureSettings(context)) return false
        val appCtx = context.applicationContext
        val serviceId = "${appCtx.packageName}/${ClipboardAccessibilityService::class.java.name}"
        return try {
            val existingA = Settings.Secure.getString(
                appCtx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            val withoutSelf = existingA.split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals(serviceId, ignoreCase = true) }
            val joinedOff = withoutSelf.joinToString(":")
            Settings.Secure.putString(
                appCtx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                joinedOff
            )
            Settings.Secure.putInt(
                appCtx.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                if (joinedOff.isNotEmpty()) 1 else 0
            )
            Thread.sleep(350L)
            val existingB = Settings.Secure.getString(
                appCtx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            val withSelf = existingB.split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals(serviceId, ignoreCase = true) }
                .toMutableList()
            withSelf.add(serviceId)
            Settings.Secure.putString(
                appCtx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                withSelf.joinToString(":")
            )
            Settings.Secure.putInt(
                appCtx.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                1
            )
            ClipboardSyncClient.logDebug("PRIV", "a11y_watchdog_rebind")
            true
        } catch (t: Throwable) {
            ClipboardSyncClient.logDebug("PRIV", "a11y_watchdog_rebind_err:${t.javaClass.simpleName}")
            false
        }
    }

    fun readClipboardViaShizuku(context: Context): ClipData? {
        if (!isShizukuAuthorized()) return null
        return try {
            val rawBinder: IBinder = SystemServiceHelper.getSystemService("clipboard") ?: return null
            val wrapped = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.content.IClipboard\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val iClipboard = asInterface.invoke(null, wrapped) ?: return null
            val methods = iClipboard.javaClass.methods.filter { it.name == "getPrimaryClip" }
            for (m in methods) {
                val params = m.parameterTypes
                val res = try {
                    when (params.size) {
                        1 -> m.invoke(iClipboard, "com.android.shell")
                        2 -> m.invoke(iClipboard, "com.android.shell", 0)
                        3 -> m.invoke(iClipboard, "com.android.shell", null, 0)
                        4 -> m.invoke(iClipboard, "com.android.shell", null, 0, 0)
                        else -> null
                    }
                } catch (_: Throwable) {
                    null
                }
                if (res is ClipData) return res
            }
            null
        } catch (_: Throwable) {
            null
        }
    }
}
