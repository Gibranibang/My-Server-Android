package com.algithaproject.myserver.android

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Industry-standard local crash & silent force-close diagnostics store.
 * Captures:
 * 1. Android 11+ ApplicationExitInfo (LMK/OOM, native crash, ANR, freezer, silent OS kills).
 * 2. Uncaught JVM/Kotlin exceptions.
 * 3. WebView renderer crashes/OOM (onRenderProcessGone).
 * 4. Low-memory pressure breadcrumbs (onTrimMemory).
 * 5. Uncaught frontend JavaScript errors & unhandled promise rejections.
 */
object CrashDiagnosticsStore {
    private const val STORE_FILE = "crash_diagnostics_v1.json"
    private const val LEGACY_LOG_FILE = "last_crash_log.txt"
    private const val MAX_ENTRIES = 40
    private const val MAX_TRACE_CHARS = 6144
    private const val CRASH_MERGE_WINDOW_MS = 5_000L

    @Synchronized
    private fun readEntries(context: Context): JSONArray {
        return try {
            val f = File(context.filesDir, STORE_FILE)
            if (!f.exists() || !f.isFile) return JSONArray()
            val raw = f.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) JSONArray() else JSONArray(raw)
        } catch (_: Throwable) {
            JSONArray()
        }
    }

    @Synchronized
    private fun writeEntriesAtomic(context: Context, arr: JSONArray) {
        try {
            val f = File(context.filesDir, STORE_FILE)
            val tmp = File(context.filesDir, "$STORE_FILE.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(arr.toString(), Charsets.UTF_8)
                try { tmp.delete() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
        }
    }

    private fun readAppVersion(context: Context): String {
        return try {
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            pi.versionName ?: "unknown"
        } catch (_: Throwable) {
            "unknown"
        }
    }

    private fun readMemorySnapshot(context: Context): Triple<Long, Long, Boolean> {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return Triple(0L, 0L, false)
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            Triple(
                mi.totalMem / (1024L * 1024L),
                mi.availMem / (1024L * 1024L),
                mi.lowMemory
            )
        } catch (_: Throwable) {
            Triple(0L, 0L, false)
        }
    }

    @Synchronized
    fun record(
        context: Context,
        kind: String,
        severity: String,
        summary: String,
        details: String,
        customId: String? = null,
        customTs: Long? = null
    ) {
        try {
            val appCtx = context.applicationContext
            val existing = readEntries(appCtx)
            val entryId = customId?.takeIf { it.isNotBlank() }
                ?: "${kind}_${System.currentTimeMillis()}_${(Math.random() * 10000).toInt()}"
            if (customId != null) {
                for (i in 0 until existing.length()) {
                    val item = existing.optJSONObject(i) ?: continue
                    if (item.optString("id") == entryId) return
                }
            }
            val (totalMb, availMb, lowMem) = readMemorySnapshot(appCtx)
            val obj = JSONObject().apply {
                put("id", entryId)
                put("ts", customTs ?: System.currentTimeMillis())
                put("kind", kind)
                put("severity", severity)
                put("summary", summary.take(240))
                put("details", details.take(MAX_TRACE_CHARS))
                put("app_version", readAppVersion(appCtx))
                put("android_sdk", Build.VERSION.SDK_INT)
                put("device", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                put("avail_ram_mb", availMb)
                put("total_ram_mb", totalMb)
                put("low_memory", lowMem)
            }
            val next = JSONArray()
            next.put(obj)
            for (i in 0 until existing.length()) {
                if (next.length() >= MAX_ENTRIES) break
                val prev = existing.optJSONObject(i) ?: continue
                next.put(prev)
            }
            writeEntriesAtomic(appCtx, next)
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    private fun recordProcessExitOrMerge(
        context: Context,
        kind: String,
        severity: String,
        summary: String,
        details: String,
        dedupeId: String,
        exitTs: Long
    ) {
        if (kind == "JVM_CRASH") {
            try {
                val appCtx = context.applicationContext
                val existing = readEntries(appCtx)
                for (i in 0 until existing.length()) {
                    val item = existing.optJSONObject(i) ?: continue
                    if (item.optString("kind") != "UNCAUGHT_EXCEPTION") continue
                    val itemTs = item.optLong("ts", 0L)
                    if (Math.abs(itemTs - exitTs) > CRASH_MERGE_WINDOW_MS) continue
                    val prevMerged = item.optString("merged_exit_id", "")
                    val prevDetails = item.optString("details", "")
                    if (prevMerged == dedupeId) return
                    if (!prevDetails.contains("--- OS Exit Info ---")) {
                        val merged = (prevDetails.trimEnd() + "\n--- OS Exit Info ---\n" + details.trim()).take(MAX_TRACE_CHARS)
                        item.put("details", merged)
                    }
                    item.put("merged_exit_id", dedupeId)
                    writeEntriesAtomic(appCtx, existing)
                    return
                }
            } catch (_: Throwable) {
            }
        }
        record(
            context = context,
            kind = kind,
            severity = severity,
            summary = summary,
            details = details,
            customId = dedupeId,
            customTs = exitTs
        )
    }

    @Synchronized
    private fun cleanupLegacyDuplicatesAndNoise(context: Context) {
        try {
            val appCtx = context.applicationContext
            val existing = readEntries(appCtx)
            if (existing.length() == 0) return
            val kept = mutableListOf<JSONObject>()
            val dropIndices = HashSet<Int>()
            var changed = false
            val uncaughtList = mutableListOf<JSONObject>()
            for (i in 0 until existing.length()) {
                val item = existing.optJSONObject(i) ?: continue
                val kind = item.optString("kind", "")
                val details = item.optString("details", "")
                if (kind == "OS_OTHER_KILL" &&
                    (details.contains(":sandboxed_process") || details.contains(":privileged_process")) &&
                    details.contains("ISOLATED NOT NEEDED", ignoreCase = true)
                ) {
                    dropIndices.add(i)
                    changed = true
                    continue
                }
                if (kind == "UNCAUGHT_EXCEPTION") {
                    uncaughtList.add(item)
                }
            }
            for (i in 0 until existing.length()) {
                if (dropIndices.contains(i)) continue
                val item = existing.optJSONObject(i) ?: continue
                if (item.optString("kind", "") == "JVM_CRASH") {
                    val exitTs = item.optLong("ts", 0L)
                    val match = uncaughtList.firstOrNull { u ->
                        Math.abs(u.optLong("ts", 0L) - exitTs) <= CRASH_MERGE_WINDOW_MS
                    }
                    if (match != null) {
                        val exitDetails = item.optString("details", "").trim()
                        val matchDetails = match.optString("details", "")
                        if (exitDetails.isNotEmpty() && !matchDetails.contains("--- OS Exit Info ---")) {
                            match.put(
                                "details",
                                (matchDetails.trimEnd() + "\n--- OS Exit Info ---\n" + exitDetails).take(MAX_TRACE_CHARS)
                            )
                        }
                        val exitId = item.optString("id", "")
                        if (exitId.isNotEmpty() && match.optString("merged_exit_id").isEmpty()) {
                            match.put("merged_exit_id", exitId)
                        }
                        changed = true
                        continue
                    }
                }
                kept.add(item)
            }
            if (changed) {
                val next = JSONArray()
                for (item in kept) next.put(item)
                writeEntriesAtomic(appCtx, next)
            }
        } catch (_: Throwable) {
        }
    }

    fun captureHistoricalProcessExits(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val appCtx = context.applicationContext
            cleanupLegacyDuplicatesAndNoise(appCtx)
            val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val reasons = am.getHistoricalProcessExitReasons(appCtx.packageName, 0, 15)
            for (info in reasons.asReversed()) {
                val r = info.reason
                val imp = info.importance
                val procName = info.processName.orEmpty()
                val descRaw = info.description.orEmpty()
                val isSandboxedWebView = procName.contains(":sandboxed_process") || procName.contains(":privileged_process")
                if (isSandboxedWebView && (r == ApplicationExitInfo.REASON_OTHER || descRaw.contains("ISOLATED NOT NEEDED", ignoreCase = true))) {
                    continue
                }
                val mapped: Pair<String, Pair<String, String>>? = when (r) {
                    ApplicationExitInfo.REASON_LOW_MEMORY ->
                        "LMK_OOM" to ("fatal" to "Silent OS Kill: Low Memory (LMK)")
                    ApplicationExitInfo.REASON_CRASH_NATIVE ->
                        "NATIVE_CRASH" to ("fatal" to "Native Crash (SIGSEGV/SIGABRT)")
                    ApplicationExitInfo.REASON_CRASH ->
                        "JVM_CRASH" to ("fatal" to "App Crash (Uncaught Exception)")
                    ApplicationExitInfo.REASON_ANR ->
                        "ANR" to ("fatal" to "App Not Responding (ANR)")
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE ->
                        "RESOURCE_KILL" to ("warn" to "Killed: Excessive Resource Usage")
                    ApplicationExitInfo.REASON_FREEZER ->
                        "FREEZER_KILL" to ("warn" to "Killed: Background Freezer / OS")
                    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE ->
                        "INIT_FAILURE" to ("fatal" to "Initialization Failure")
                    ApplicationExitInfo.REASON_SIGNALED ->
                        "SIGNAL_KILL" to ("warn" to "Process Terminated by Signal (${info.status})")
                    ApplicationExitInfo.REASON_OTHER -> {
                        if (imp <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE) {
                            "OS_OTHER_KILL" to ("warn" to "Silent OS Termination (Importance $imp)")
                        } else {
                            null
                        }
                    }
                    else -> null
                }
                if (mapped == null) continue
                val (kind, sevAndTitle) = mapped
                val (severity, summary) = sevAndTitle
                val pssMb = info.pss / 1024L
                val rssMb = info.rss / 1024L
                val desc = info.description?.takeIf { it.isNotBlank() } ?: "No system description"
                val traceText = try {
                    info.traceInputStream?.use { inp ->
                        val buf = ByteArray(MAX_TRACE_CHARS)
                        val n = inp.read(buf)
                        if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
                    } ?: ""
                } catch (_: Throwable) {
                    ""
                }
                val details = buildString {
                    append("Process: ").append(info.processName).append(" (pid=").append(info.pid).append(")\n")
                    append("Reason code: ").append(r).append(" | Status: ").append(info.status).append("\n")
                    append("Importance: ").append(imp).append(" | PSS: ").append(pssMb).append(" MB | RSS: ").append(rssMb).append(" MB\n")
                    append("Description: ").append(desc)
                    if (traceText.isNotBlank()) {
                        append("\n--- Trace ---\n").append(traceText.trim())
                    }
                }
                val dedupeId = "exit_${info.timestamp}_${info.pid}"
                recordProcessExitOrMerge(
                    context = appCtx,
                    kind = kind,
                    severity = severity,
                    summary = summary,
                    details = details,
                    dedupeId = dedupeId,
                    exitTs = info.timestamp
                )
            }
            cleanupLegacyDuplicatesAndNoise(appCtx)
        } catch (_: Throwable) {
        }
    }

    fun getDiagnosticsPayloadJson(context: Context): String {
        return try {
            val appCtx = context.applicationContext
            val (totalMb, availMb, lowMem) = readMemorySnapshot(appCtx)
            JSONObject().apply {
                put("app_version", readAppVersion(appCtx))
                put("android_sdk", Build.VERSION.SDK_INT)
                put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                put("total_ram_mb", totalMb)
                put("avail_ram_mb", availMb)
                put("low_memory", lowMem)
                put("entries", readEntries(appCtx))
            }.toString()
        } catch (_: Throwable) {
            "{\"entries\":[]}"
        }
    }

    fun buildPlainTextReport(context: Context): String {
        val appCtx = context.applicationContext
        val (totalMb, availMb, lowMem) = readMemorySnapshot(appCtx)
        val entries = readEntries(appCtx)
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return buildString {
            append("=== My-Server Android Crash & Exit Report ===\n")
            append("App Version: ").append(readAppVersion(appCtx)).append("\n")
            append("Device: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("RAM: ").append(availMb).append(" MB free / ").append(totalMb).append(" MB total (lowMemory=").append(lowMem).append(")\n")
            append("Entries: ").append(entries.length()).append("\n\n")
            if (entries.length() == 0) {
                append("No crash or silent exit events recorded.\n")
            } else {
                for (i in 0 until entries.length()) {
                    val e = entries.optJSONObject(i) ?: continue
                    val ts = e.optLong("ts", 0L)
                    val dateStr = if (ts > 0L) df.format(Date(ts)) else "unknown"
                    val ver = e.optString("app_version", "?").ifBlank { "?" }
                    append("[").append(e.optString("severity", "info").uppercase(Locale.US)).append("] ")
                    append(e.optString("kind", "UNKNOWN")).append(" (v").append(ver).append(") @ ").append(dateStr).append("\n")
                    append("Summary: ").append(e.optString("summary", "")).append("\n")
                    val det = e.optString("details", "").trim()
                    if (det.isNotEmpty()) append(det).append("\n")
                    append("\n----------------------------------------\n\n")
                }
            }
        }
    }

    @Synchronized
    fun clear(context: Context): Boolean {
        return try {
            val appCtx = context.applicationContext
            val f1 = File(appCtx.filesDir, STORE_FILE)
            val f2 = File(appCtx.filesDir, LEGACY_LOG_FILE)
            if (f1.exists()) f1.delete()
            if (f2.exists()) f2.delete()
            true
        } catch (_: Throwable) {
            false
        }
    }
}
