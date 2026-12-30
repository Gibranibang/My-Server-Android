package com.algithaproject.myserver.android

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Enumerates user-launchable Android apps (`ACTION_MAIN` + `CATEGORY_LAUNCHER`)
 * for the Remote Phone Multi-Window App Picker (`Fase 2`).
 *
 * - Excludes My-Server's own package to prevent self-mirror loops.
 * - Lazily renders 48x48 PNG icons with in-memory + disk caching.
 * - Splits WebSocket responses so every packet stays strictly under 48 KB
 *   (well below Backend `MAX_SIGNALING_MSG_BYTES = 65536`).
 */
object AndroidAppCatalog {
    data class AppEntry(
        val packageName: String,
        val label: String,
        val versionCode: Long
    )

    private const val ICON_SIZE_PX = 48
    private const val ICON_FALLBACK_SIZE_PX = 36
    private const val MAX_ICON_RAW_BYTES = 3200
    private const val MAX_WS_PAYLOAD_BYTES = 46_000
    private const val MAX_LIST_BATCH = 200
    private const val MAX_ICON_BATCH = 10
    private const val DISK_CACHE_DIR = "myserver_app_icons_v1"
    private const val CATALOG_TTL_MS = 30_000L

    private val iconMemCache = ConcurrentHashMap<String, String>()
    private val pkgRegex = Regex("^[A-Za-z0-9._]{1,160}$")

    @Volatile
    private var cachedApps: List<AppEntry> = emptyList()

    @Volatile
    private var cachedAtMs: Long = 0L

    fun isValidPackageName(pkg: String): Boolean {
        return pkgRegex.matches(pkg.trim())
    }

    fun listLaunchableApps(context: Context, forceRefresh: Boolean = false): List<AppEntry> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedApps.isNotEmpty() && (now - cachedAtMs) < CATALOG_TTL_MS) {
            return cachedApps
        }
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolved: List<ResolveInfo> = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        } catch (_: Throwable) {
            emptyList()
        }

        val selfPkg = context.packageName
        val seen = HashSet<String>(resolved.size)
        val out = ArrayList<AppEntry>(resolved.size)
        for (ri in resolved) {
            val actInfo = ri.activityInfo ?: continue
            val pkg = actInfo.packageName?.trim() ?: continue
            if (pkg.isEmpty() || pkg == selfPkg || !isValidPackageName(pkg)) continue
            if (!seen.add(pkg)) continue
            val rawLabel = try {
                ri.loadLabel(pm)?.toString()?.trim().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            val label = rawLabel.ifEmpty { pkg.substringAfterLast('.') }.take(64)
            val vcode = try {
                val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    pInfo.versionCode.toLong()
                }
            } catch (_: Throwable) {
                0L
            }
            out.add(AppEntry(packageName = pkg, label = label, versionCode = vcode))
        }
        out.sortBy { it.label.lowercase(Locale.ROOT) }
        cachedApps = out
        cachedAtMs = now
        return out
    }

    private fun hashKey(packageName: String, versionCode: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$packageName@$versionCode".toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun renderDrawableToPngBase64(drawable: Drawable, sizePx: Int): ByteArray? {
        val bmp = try {
            if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
                Bitmap.createScaledBitmap(drawable.bitmap, sizePx, sizePx, true)
            } else {
                Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).also { target ->
                    val canvas = Canvas(target)
                    drawable.setBounds(0, 0, sizePx, sizePx)
                    drawable.draw(canvas)
                }
            }
        } catch (_: Throwable) {
            return null
        }
        return try {
            val out = ByteArrayOutputStream(2048)
            val ok = bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            if (!ok) null else out.toByteArray()
        } catch (_: Throwable) {
            null
        } finally {
            try {
                if (!(drawable is BitmapDrawable && drawable.bitmap === bmp)) {
                    bmp.recycle()
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun getIconBase64(context: Context, packageName: String, versionCode: Long = 0L): String? {
        if (!isValidPackageName(packageName)) return null
        val memKey = "$packageName@$versionCode"
        iconMemCache[memKey]?.let { return it }

        val dir = File(context.cacheDir, DISK_CACHE_DIR)
        val diskFile = File(dir, "${hashKey(packageName, versionCode)}.b64")
        if (diskFile.isFile && diskFile.length() in 16..8192) {
            val cached = try {
                diskFile.readText(Charsets.UTF_8).trim()
            } catch (_: Throwable) {
                ""
            }
            if (cached.isNotEmpty()) {
                iconMemCache[memKey] = cached
                return cached
            }
        }

        val drawable = try {
            context.packageManager.getApplicationIcon(packageName)
        } catch (_: Throwable) {
            return null
        }

        var png = renderDrawableToPngBase64(drawable, ICON_SIZE_PX) ?: return null
        if (png.size > MAX_ICON_RAW_BYTES) {
            renderDrawableToPngBase64(drawable, ICON_FALLBACK_SIZE_PX)?.let { smaller ->
                png = smaller
            }
        }
        val b64 = Base64.encodeToString(png, Base64.NO_WRAP)
        if (b64.length > 6000) return null
        iconMemCache[memKey] = b64
        try {
            if (!dir.exists()) dir.mkdirs()
            diskFile.writeText(b64, Charsets.UTF_8)
        } catch (_: Throwable) {
        }
        return b64
    }

    /**
     * Builds one or more `app_catalog_response` JSON payloads fitting comfortably
     * inside `MAX_SIGNALING_MSG_BYTES`.
     */
    fun buildCatalogResponses(
        context: Context,
        targetDeviceId: String,
        parentHostDeviceId: String,
        requestId: String,
        includeIcons: Boolean,
        requestedPackages: List<String>,
        offset: Int,
        limit: Int,
        forceRefresh: Boolean
    ): List<JSONObject> {
        val allApps = listLaunchableApps(context, forceRefresh = forceRefresh)
        val byPkg = allApps.associateBy { it.packageName }

        // Mode A: lazy icon fetch for specific packages
        if (requestedPackages.isNotEmpty()) {
            val unique = requestedPackages
                .map { it.trim() }
                .filter { isValidPackageName(it) && byPkg.containsKey(it) }
                .distinct()
                .take(36)
            val messages = ArrayList<JSONObject>()
            var batch = JSONArray()
            var idx = 0
            while (idx < unique.size) {
                val pkg = unique[idx]
                val entry = byPkg[pkg]!!
                val icon = getIconBase64(context, pkg, entry.versionCode)
                val item = JSONObject().apply {
                    put("packageName", entry.packageName)
                    put("label", entry.label)
                    if (!icon.isNullOrEmpty()) {
                        put("iconBase64", icon)
                    }
                }
                batch.put(item)
                val candidate = JSONObject().apply {
                    put("type", "app_catalog_response")
                    put("target_device_id", targetDeviceId)
                    put("host_device_id", parentHostDeviceId)
                    put("parent_host_device_id", parentHostDeviceId)
                    if (requestId.isNotEmpty()) put("request_id", requestId)
                    put("icons_only", true)
                    put("total", allApps.size)
                    put("offset", idx)
                    put("done", idx == unique.lastIndex)
                    put("apps", batch)
                }
                val tooBig = batch.length() >= MAX_ICON_BATCH ||
                    candidate.toString().toByteArray(Charsets.UTF_8).size > MAX_WS_PAYLOAD_BYTES
                if (tooBig && batch.length() > 1) {
                    batch.remove(batch.length() - 1)
                    val flushed = JSONObject().apply {
                        put("type", "app_catalog_response")
                        put("target_device_id", targetDeviceId)
                        put("host_device_id", parentHostDeviceId)
                        put("parent_host_device_id", parentHostDeviceId)
                        if (requestId.isNotEmpty()) put("request_id", requestId)
                        put("icons_only", true)
                        put("total", allApps.size)
                        put("offset", idx)
                        put("done", false)
                        put("apps", batch)
                    }
                    messages.add(flushed)
                    batch = JSONArray()
                    continue
                }
                if (tooBig || idx == unique.lastIndex) {
                    messages.add(candidate)
                    batch = JSONArray()
                }
                idx++
            }
            if (messages.isEmpty()) {
                messages.add(JSONObject().apply {
                    put("type", "app_catalog_response")
                    put("target_device_id", targetDeviceId)
                    put("host_device_id", parentHostDeviceId)
                    put("parent_host_device_id", parentHostDeviceId)
                    if (requestId.isNotEmpty()) put("request_id", requestId)
                    put("icons_only", true)
                    put("total", allApps.size)
                    put("offset", 0)
                    put("done", true)
                    put("apps", JSONArray())
                })
            }
            return messages
        }

        // Mode B: full lightweight list (paginated if needed)
        val safeOffset = offset.coerceIn(0, allApps.size)
        val effLimit = if (includeIcons) {
            limit.coerceIn(1, MAX_ICON_BATCH)
        } else {
            limit.coerceIn(1, MAX_LIST_BATCH)
        }
        val sliceEnd = minOf(allApps.size, safeOffset + effLimit)
        val messages = ArrayList<JSONObject>()
        var batch = JSONArray()
        var batchStart = safeOffset
        var i = safeOffset
        while (i < sliceEnd) {
            val entry = allApps[i]
            val item = JSONObject().apply {
                put("packageName", entry.packageName)
                put("label", entry.label)
                if (includeIcons) {
                    val icon = getIconBase64(context, entry.packageName, entry.versionCode)
                    if (!icon.isNullOrEmpty()) {
                        put("iconBase64", icon)
                    }
                }
            }
            batch.put(item)
            val isLast = (i == sliceEnd - 1)
            val done = isLast && sliceEnd >= allApps.size
            val candidate = JSONObject().apply {
                put("type", "app_catalog_response")
                put("target_device_id", targetDeviceId)
                put("host_device_id", parentHostDeviceId)
                put("parent_host_device_id", parentHostDeviceId)
                if (requestId.isNotEmpty()) put("request_id", requestId)
                put("icons_only", false)
                put("total", allApps.size)
                put("offset", batchStart)
                put("done", done)
                put("apps", batch)
            }
            val tooBig = candidate.toString().toByteArray(Charsets.UTF_8).size > MAX_WS_PAYLOAD_BYTES
            if (tooBig && batch.length() > 1) {
                batch.remove(batch.length() - 1)
                messages.add(JSONObject().apply {
                    put("type", "app_catalog_response")
                    put("target_device_id", targetDeviceId)
                    put("host_device_id", parentHostDeviceId)
                    put("parent_host_device_id", parentHostDeviceId)
                    if (requestId.isNotEmpty()) put("request_id", requestId)
                    put("icons_only", false)
                    put("total", allApps.size)
                    put("offset", batchStart)
                    put("done", false)
                    put("apps", batch)
                })
                batch = JSONArray()
                batchStart = i
                continue
            }
            if (tooBig || isLast) {
                messages.add(candidate)
                batch = JSONArray()
                batchStart = i + 1
            }
            i++
        }
        if (messages.isEmpty()) {
            messages.add(JSONObject().apply {
                put("type", "app_catalog_response")
                put("target_device_id", targetDeviceId)
                put("host_device_id", parentHostDeviceId)
                put("parent_host_device_id", parentHostDeviceId)
                if (requestId.isNotEmpty()) put("request_id", requestId)
                put("icons_only", false)
                put("total", allApps.size)
                put("offset", safeOffset)
                put("done", true)
                put("apps", JSONArray())
            })
        }
        return messages
    }
}
