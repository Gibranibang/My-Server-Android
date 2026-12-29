package com.algithaproject.myserver.android

import android.content.Context
import android.webkit.MimeTypeMap
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dedicated loopback HTTP/1.1 Range server on 127.0.0.1 for local/phone media playback.
 * Keeps HTML5 <audio> streaming completely off WebViewClient.shouldInterceptRequest()
 * so artwork extraction and WebView IO pool congestion cannot stall or break audio.
 */
object LocalMediaHttpServer {

    private const val LOCAL_MEDIA_PATH = "/_local_media"
    private const val STREAM_CHUNK_BYTES = 65536
    private const val SOCKET_TIMEOUT_MS = 15_000
    private const val MAX_HEADERS = 64
    private const val MAX_HEADER_BYTES = 8192

    private val lock = Any()
    private val threadSeq = AtomicInteger(1)
    private val rng = SecureRandom()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var authToken: String = ""

    private var workerPool: ExecutorService? = null

    fun getBoundPort(): Int {
        val srv = serverSocket ?: return -1
        return if (!srv.isClosed && srv.isBound) srv.localPort else -1
    }

    private fun generateTokenHex(): String {
        val bytes = ByteArray(16)
        rng.nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    private fun ensureWorkerPool(): ExecutorService {
        var pool = workerPool
        if (pool == null || pool.isShutdown || pool.isTerminated) {
            pool = Executors.newCachedThreadPool(ThreadFactory { runnable ->
                Thread(runnable, "MyServer-LocalMedia-${threadSeq.getAndIncrement()}").apply {
                    isDaemon = true
                }
            })
            workerPool = pool
        }
        return pool
    }

    fun ensureStarted(context: Context): Pair<String, String>? {
        synchronized(lock) {
            appContext = context.applicationContext
            val existing = serverSocket
            if (existing != null && !existing.isClosed && existing.isBound && authToken.isNotEmpty()) {
                return Pair("http://127.0.0.1:${existing.localPort}", authToken)
            }
            try { existing?.close() } catch (_: Throwable) {}
            serverSocket = null
            if (authToken.isEmpty()) {
                authToken = generateTokenHex()
            }
            return try {
                val srv = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
                serverSocket = srv
                val pool = ensureWorkerPool()
                val t = Thread({
                    while (!srv.isClosed) {
                        val client = try {
                            srv.accept()
                        } catch (_: IOException) {
                            break
                        } catch (_: Throwable) {
                            break
                        }
                        try {
                            pool.execute { handleClient(client) }
                        } catch (_: Throwable) {
                            try { client.close() } catch (_: Throwable) {}
                        }
                    }
                }, "MyServer-LocalMediaAccept").apply {
                    isDaemon = true
                }
                acceptThread = t
                t.start()
                Pair("http://127.0.0.1:${srv.localPort}", authToken)
            } catch (_: Throwable) {
                try { serverSocket?.close() } catch (_: Throwable) {}
                serverSocket = null
                null
            }
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val ab = a.toByteArray(Charsets.UTF_8)
        val bb = b.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(ab, bb)
    }

    private fun hexVal(c: Char): Int {
        return when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> (c - 'a') + 10
            in 'A'..'F' -> (c - 'A') + 10
            else -> -1
        }
    }

    /**
     * Strict UTF-8 percent-decoder that preserves literal '+' characters so
     * filenames containing '+', '#', '%', '&', spaces, or Unicode decode losslessly.
     */
    private fun percentDecodeUtf8(s: String): String {
        if (s.indexOf('%') < 0) return s
        val out = ByteArrayOutputStream(s.length)
        var i = 0
        val n = s.length
        while (i < n) {
            val c = s[i]
            if (c == '%' && i + 2 < n) {
                val hi = hexVal(s[i + 1])
                val lo = hexVal(s[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            if (c.code < 0x80) {
                out.write(c.code)
            } else {
                val encoded = c.toString().toByteArray(Charsets.UTF_8)
                out.write(encoded, 0, encoded.size)
            }
            i++
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        val params = LinkedHashMap<String, String>()
        if (query.isEmpty()) return params
        val parts = query.split('&')
        for (part in parts) {
            if (part.isEmpty()) continue
            val eqIdx = part.indexOf('=')
            val rawKey = if (eqIdx >= 0) part.substring(0, eqIdx) else part
            val rawVal = if (eqIdx >= 0) part.substring(eqIdx + 1) else ""
            val key = percentDecodeUtf8(rawKey)
            val value = percentDecodeUtf8(rawVal)
            if (key.isNotEmpty()) {
                params[key] = value
            }
        }
        return params
    }

    private fun resolveMimeType(file: File): String {
        val ext = file.extension.lowercase(Locale.ROOT)
        val explicit = when (ext) {
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "m4a", "m4b", "m4p" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ogg", "oga" -> "audio/ogg"
            "opus" -> "audio/opus"
            "wav" -> "audio/wav"
            "wma" -> "audio/x-ms-wma"
            "aif", "aiff" -> "audio/aiff"
            "amr" -> "audio/amr"
            "3gp" -> "audio/3gpp"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> null
        }
        if (explicit != null) return explicit
        return if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        } else {
            "application/octet-stream"
        }
    }

    private fun writeHeaders(
        out: BufferedOutputStream,
        statusCode: Int,
        reason: String,
        headers: List<Pair<String, String>>
    ) {
        val sb = StringBuilder(512)
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
        for ((k, v) in headers) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun writeSimpleResponse(
        out: BufferedOutputStream,
        statusCode: Int,
        reason: String,
        body: String = "",
        extraHeaders: List<Pair<String, String>> = emptyList(),
        isHead: Boolean = false
    ) {
        val bodyBytes = if (body.isEmpty()) ByteArray(0) else body.toByteArray(Charsets.UTF_8)
        val headers = ArrayList<Pair<String, String>>(extraHeaders.size + 6)
        headers.add("Content-Type" to "text/plain; charset=utf-8")
        headers.add("Content-Length" to bodyBytes.size.toString())
        headers.add("Cache-Control" to "no-store")
        headers.add("Access-Control-Allow-Origin" to "*")
        headers.add("Access-Control-Expose-Headers" to "Content-Range, Content-Length, Accept-Ranges, Content-Type")
        headers.add("Connection" to "close")
        headers.addAll(extraHeaders)
        writeHeaders(out, statusCode, reason, headers)
        if (!isHead && bodyBytes.isNotEmpty()) {
            out.write(bodyBytes)
        }
        out.flush()
    }

    private fun handleClient(socket: Socket) {
        var raf: RandomAccessFile? = null
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            socket.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1), 4096)
            val out = BufferedOutputStream(socket.getOutputStream(), STREAM_CHUNK_BYTES)

            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) {
                writeSimpleResponse(out, 400, "Bad Request", "Bad Request")
                return
            }
            val method = parts[0].trim().uppercase(Locale.ROOT)
            val rawTarget = parts[1].trim()

            val headers = LinkedHashMap<String, String>()
            var headerBytes = requestLine.length + 2
            var headerCount = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                headerBytes += line.length + 2
                headerCount++
                if (headerCount > MAX_HEADERS || headerBytes > MAX_HEADER_BYTES) {
                    writeSimpleResponse(out, 431, "Request Header Fields Too Large", "Headers too large")
                    return
                }
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    if (name.isNotEmpty()) {
                        headers[name] = value
                    }
                }
            }

            if (method == "OPTIONS") {
                writeHeaders(
                    out,
                    204,
                    "No Content",
                    listOf(
                        "Access-Control-Allow-Origin" to "*",
                        "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
                        "Access-Control-Allow-Headers" to "Range, If-Range, Origin, Accept",
                        "Access-Control-Expose-Headers" to "Content-Range, Content-Length, Accept-Ranges, Content-Type",
                        "Access-Control-Max-Age" to "86400",
                        "Cache-Control" to "no-store",
                        "Content-Length" to "0",
                        "Connection" to "close"
                    )
                )
                out.flush()
                return
            }

            if (method != "GET" && method != "HEAD") {
                writeSimpleResponse(
                    out,
                    405,
                    "Method Not Allowed",
                    "Method Not Allowed",
                    listOf("Allow" to "GET, HEAD, OPTIONS")
                )
                return
            }
            val isHead = method == "HEAD"

            val qIdx = rawTarget.indexOf('?')
            val pathPart = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
            val queryPart = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
            if (pathPart != LOCAL_MEDIA_PATH) {
                writeSimpleResponse(out, 404, "Not Found", "Not Found", isHead = isHead)
                return
            }

            val params = parseQueryParams(queryPart)
            val token = params["t"] ?: ""
            val expectedToken = authToken
            if (expectedToken.isEmpty() || token.isEmpty() || !constantTimeEquals(token, expectedToken)) {
                writeSimpleResponse(out, 403, "Forbidden", "Forbidden", isHead = isHead)
                return
            }

            val ctx = appContext
            if (ctx == null || !MainActivity.hasMusicStoragePerm(ctx)) {
                writeSimpleResponse(out, 403, "Forbidden", "Storage permission required", isHead = isHead)
                return
            }

            val rawPath = params["path"] ?: ""
            if (rawPath.isBlank()) {
                writeSimpleResponse(out, 400, "Bad Request", "Missing path", isHead = isHead)
                return
            }

            val target = try {
                File(rawPath).canonicalFile
            } catch (_: Throwable) {
                writeSimpleResponse(out, 404, "Not Found", "File not found", isHead = isHead)
                return
            }

            val roots = MainActivity.collectAllowedLocalRoots(ctx)
            val allowed = roots.any { r ->
                target.absolutePath == r.absolutePath ||
                    target.absolutePath.startsWith(r.absolutePath.trimEnd('/') + "/")
            }
            if (!allowed || !target.exists() || !target.isFile) {
                writeSimpleResponse(out, 404, "Not Found", "File not found", isHead = isHead)
                return
            }

            val mime = resolveMimeType(target)
            val fileLen = target.length()
            val etag = "\"${fileLen.toString(16)}-${target.lastModified().toString(16)}\""

            var rangeHeader = headers["range"]?.trim()
            val ifRange = headers["if-range"]?.trim()
            if (!ifRange.isNullOrEmpty() && ifRange != etag) {
                rangeHeader = null
            }

            var statusCode = 200
            var reason = "OK"
            var start = 0L
            var end = if (fileLen > 0L) fileLen - 1L else 0L

            if (!rangeHeader.isNullOrEmpty() && rangeHeader.lowercase(Locale.ROOT).startsWith("bytes=") && fileLen > 0L) {
                val rangeSpec = rangeHeader.substring(6).substringBefore(',').trim()
                val dashIdx = rangeSpec.indexOf('-')
                var validRange = dashIdx >= 0
                var parsedStart = 0L
                var parsedEnd = fileLen - 1L
                if (validRange) {
                    val startStr = rangeSpec.substring(0, dashIdx).trim()
                    val endStr = rangeSpec.substring(dashIdx + 1).trim()
                    if (startStr.isEmpty() && endStr.isNotEmpty()) {
                        val suffixLen = endStr.toLongOrNull()
                        if (suffixLen == null || suffixLen <= 0L) {
                            validRange = false
                        } else {
                            parsedStart = if (suffixLen >= fileLen) 0L else (fileLen - suffixLen)
                            parsedEnd = fileLen - 1L
                        }
                    } else if (startStr.isNotEmpty()) {
                        val sVal = startStr.toLongOrNull()
                        val eVal = if (endStr.isEmpty()) (fileLen - 1L) else endStr.toLongOrNull()
                        if (sVal == null || eVal == null || sVal < 0L || eVal < sVal || sVal >= fileLen) {
                            validRange = false
                        } else {
                            parsedStart = sVal
                            parsedEnd = if (eVal >= fileLen) (fileLen - 1L) else eVal
                        }
                    } else {
                        validRange = false
                    }
                }
                if (!validRange || parsedStart >= fileLen || parsedEnd < parsedStart) {
                    writeHeaders(
                        out,
                        416,
                        "Range Not Satisfiable",
                        listOf(
                            "Content-Type" to "text/plain; charset=utf-8",
                            "Accept-Ranges" to "bytes",
                            "Content-Range" to "bytes */$fileLen",
                            "Content-Length" to "0",
                            "ETag" to etag,
                            "Cache-Control" to "no-store",
                            "Access-Control-Allow-Origin" to "*",
                            "Access-Control-Expose-Headers" to "Content-Range, Content-Length, Accept-Ranges, Content-Type",
                            "Connection" to "close"
                        )
                    )
                    out.flush()
                    return
                }
                statusCode = 206
                reason = "Partial Content"
                start = parsedStart
                end = parsedEnd
            }

            val contentLen = if (fileLen <= 0L) 0L else (end - start + 1L)
            val respHeaders = ArrayList<Pair<String, String>>(9)
            respHeaders.add("Content-Type" to mime)
            respHeaders.add("Accept-Ranges" to "bytes")
            if (statusCode == 206) {
                respHeaders.add("Content-Range" to "bytes $start-$end/$fileLen")
            }
            respHeaders.add("Content-Length" to contentLen.toString())
            respHeaders.add("ETag" to etag)
            respHeaders.add("Cache-Control" to "no-store")
            respHeaders.add("Access-Control-Allow-Origin" to "*")
            respHeaders.add("Access-Control-Expose-Headers" to "Content-Range, Content-Length, Accept-Ranges, Content-Type")
            respHeaders.add("Connection" to "close")

            writeHeaders(out, statusCode, reason, respHeaders)
            if (isHead || contentLen <= 0L) {
                out.flush()
                return
            }

            val openedRaf = RandomAccessFile(target, "r")
            raf = openedRaf
            if (start > 0L) {
                openedRaf.seek(start)
            }
            val buf = ByteArray(STREAM_CHUNK_BYTES)
            var remaining = contentLen
            while (remaining > 0L) {
                val toRead = if (remaining > buf.size.toLong()) buf.size else remaining.toInt()
                val n = openedRaf.read(buf, 0, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n.toLong()
            }
            out.flush()
        } catch (_: IOException) {
            // Client aborted or closed mid-stream (normal on seek/track switch).
        } catch (_: Throwable) {
        } finally {
            try { raf?.close() } catch (_: Throwable) {}
            try { socket.close() } catch (_: Throwable) {}
        }
    }
}
