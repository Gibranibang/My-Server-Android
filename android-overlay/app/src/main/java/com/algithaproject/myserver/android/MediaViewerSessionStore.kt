package com.algithaproject.myserver.android

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class MediaViewerItem(
    val name: String,
    val relativePath: String,
    val mediaKind: String = "video",
    val extension: String = "",
    val size: Long = 0L,
    val mtime: String = "",
    var isFavorite: Boolean = false,
    val isLocal: Boolean = false
) {
    private val normalizedExt: String
        get() = extension.ifBlank {
            val dot = relativePath.lastIndexOf('.')
            if (dot >= 0 && dot > relativePath.lastIndexOf('/')) relativePath.substring(dot) else ""
        }.lowercase()

    val isVideo: Boolean
        get() = mediaKind.equals("video", ignoreCase = true) || VIDEO_EXTS.contains(normalizedExt)

    val isAnimated: Boolean
        get() = ANIMATED_EXTS.contains(normalizedExt)

    companion object {
        private val VIDEO_EXTS = setOf(
            ".mp4", ".mkv", ".webm", ".mov", ".avi", ".m4v", ".3gp", ".ts", ".flv", ".wmv"
        )
        private val ANIMATED_EXTS = setOf(".gif", ".webp")
    }
}

data class ViewerSourceRect(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int
)

data class MediaViewerSession(
    val sessionId: String,
    val backendOrigin: String,
    val authToken: String,
    val items: MutableList<MediaViewerItem>,
    val startIndex: Int,
    val sourceRect: ViewerSourceRect? = null
)

object MediaViewerSessionStore {
    private const val MAX_SESSIONS = 4
    private val sessions = ConcurrentHashMap<String, MediaViewerSession>()
    private val sessionOrder = ArrayDeque<String>()

    @Volatile
    var onViewerClosedListener: ((lastViewedPath: String, lastIndex: Int) -> Unit)? = null

    @Volatile
    var onItemDeletedListener: ((deletedPath: String) -> Unit)? = null

    fun putSession(
        backendOrigin: String,
        authToken: String,
        items: MutableList<MediaViewerItem>,
        startIndex: Int,
        sourceRect: ViewerSourceRect? = null
    ): String {
        val id = UUID.randomUUID().toString()
        val session = MediaViewerSession(
            sessionId = id,
            backendOrigin = backendOrigin.trim().trimEnd('/'),
            authToken = authToken.trim(),
            items = items,
            startIndex = if (items.isEmpty()) 0 else startIndex.coerceIn(0, items.size - 1),
            sourceRect = sourceRect
        )
        synchronized(sessionOrder) {
            sessions[id] = session
            sessionOrder.addLast(id)
            while (sessionOrder.size > MAX_SESSIONS) {
                val oldest = sessionOrder.removeFirst()
                sessions.remove(oldest)
            }
        }
        return id
    }

    fun getSession(sessionId: String): MediaViewerSession? {
        if (sessionId.isBlank()) return null
        return sessions[sessionId]
    }

    fun removeSession(sessionId: String) {
        if (sessionId.isBlank()) return
        synchronized(sessionOrder) {
            sessions.remove(sessionId)
            sessionOrder.remove(sessionId)
        }
    }

    fun parseItemsJson(rawJson: String, defaultKind: String = "video"): MutableList<MediaViewerItem> {
        val out = mutableListOf<MediaViewerItem>()
        if (rawJson.isBlank()) return out
        try {
            val arr = JSONArray(rawJson)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rel = obj.optString("relative_path", "").trim()
                if (rel.isEmpty()) continue
                val name = obj.optString("name", "").trim().ifEmpty { rel.substringAfterLast('/') }
                val ext = obj.optString("extension", "").trim()
                val rawKind = obj.optString("media_kind", "").trim()
                val kind = rawKind.ifEmpty {
                    val lowExt = ext.ifEmpty {
                        val dot = rel.lastIndexOf('.')
                        if (dot >= 0 && dot > rel.lastIndexOf('/')) rel.substring(dot) else ""
                    }.lowercase()
                    if (lowExt in setOf(".mp4", ".mkv", ".webm", ".mov", ".avi", ".m4v", ".3gp", ".ts", ".flv", ".wmv")) {
                        "video"
                    } else {
                        defaultKind
                    }
                }
                val size = obj.optLong("size", 0L)
                val mtime = obj.optString("fs_mtime", "").trim()
                    .ifEmpty { obj.optString("mtime", "").trim() }
                val isFav = obj.optBoolean("is_favorite", false)
                val isLocal = obj.optBoolean("is_local", false) ||
                    rel.startsWith("file://") ||
                    (rel.startsWith("/") && java.io.File(rel).exists())
                out.add(
                    MediaViewerItem(
                        name = name,
                        relativePath = rel,
                        mediaKind = kind,
                        extension = ext,
                        size = size,
                        mtime = mtime,
                        isFavorite = isFav,
                        isLocal = isLocal
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun parseSourceRectJson(rawJson: String?): ViewerSourceRect? {
        if (rawJson.isNullOrBlank()) return null
        return try {
            val obj = JSONObject(rawJson)
            val w = obj.optInt("width", 0)
            val h = obj.optInt("height", 0)
            if (w <= 0 || h <= 0) null
            else ViewerSourceRect(
                left = obj.optInt("left", 0),
                top = obj.optInt("top", 0),
                width = w,
                height = h
            )
        } catch (_: Exception) {
            null
        }
    }
}
