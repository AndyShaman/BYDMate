package com.bydmate.app.keypage

import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Reason why a [LogDownloadServer] session terminated. */
enum class LogDownloadEndReason {
    DOWNLOADED,
    TOO_MANY_WRONG,
    CLOSED,
    TIMEOUT,
}

/** Delivery mode for [LogDownloadServer]. */
enum class LogDownloadMode {
    LOG_ATTACHMENT,
    IMAGE_PREVIEW_PAGE,
}

/** Localized strings rendered on the [LogDownloadMode.IMAGE_PREVIEW_PAGE] HTML page. */
data class ImagePreviewCopy(
    val title: String = "BYDMate 2026",
    val saveButtonLabel: String = "Save image",
    val saveHint: String = "Tap Save image, or press and hold the card to save to Photos",
    val langTag: String = "ru",
)

/**
 * Ephemeral single-use-token HTTP/1.1 server bound to [bindHost] on an ephemeral port for
 * downloading one recorded diagnostic log file to a phone over local Wi-Fi via QR code.
 */
@Suppress("LongParameterList")
class LogDownloadServer(
    private val file: File,
    private val onEnded: (LogDownloadEndReason) -> Unit,
    private val sessionTimeoutMs: Long = DEFAULT_SESSION_TIMEOUT_MS,
    private val maxDownloads: Int = DEFAULT_MAX_DOWNLOADS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val requestDeadlineMs: Long = DEFAULT_REQUEST_DEADLINE_MS,
    private val bindHost: String = DEFAULT_BIND_HOST,
    private val mode: LogDownloadMode = LogDownloadMode.LOG_ATTACHMENT,
    private val imagePreviewCopy: ImagePreviewCopy = ImagePreviewCopy(),
) {
    val token: String = generateToken()

    private val running = AtomicBoolean(false)
    private val ended = AtomicBoolean(false)
    private val wrongTokens = AtomicInteger(0)
    private val downloadLock = Any()
    private var inFlight: Int = 0
    private var completedDownloads: Int = 0
    private val activeSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var pool: ExecutorService? = null

    @Volatile
    private var timer: ScheduledExecutorService? = null

    val isRunning: Boolean
        get() = running.get()

    /** Builds the download URL for a phone on the car's local Wi-Fi or hotspot. */
    fun buildUrl(host: String, port: Int): String = when (mode) {
        LogDownloadMode.LOG_ATTACHMENT -> "http://$host:$port$LOG_PATH_PREFIX$token"
        LogDownloadMode.IMAGE_PREVIEW_PAGE -> "http://$host:$port$CARD_PATH_PREFIX$token"
    }

    /** Validates [file], starts listening on an ephemeral port, and returns the bound port. */
    @Suppress("TooGenericExceptionCaught") // clean up socket and executors on any startup failure before rethrowing
    fun start(): Int {
        require(file.isFile && file.canRead()) { "Log file must be a readable file: ${file.name}" }
        require(maxDownloads >= 1) { "maxDownloads must be >= 1" }
        check(running.compareAndSet(false, true)) { "LogDownloadServer is already running" }

        var ss: ServerSocket? = null
        var workers: ThreadPoolExecutor? = null
        var scheduler: ScheduledExecutorService? = null
        try {
            val boundSocket = ServerSocket()
            ss = boundSocket
            boundSocket.bind(InetSocketAddress(InetAddress.getByName(bindHost), 0), BACKLOG)
            serverSocket = boundSocket

            val createdWorkers = createDownloadWorkerPool(mode)
            workers = createdWorkers
            pool = createdWorkers

            if (sessionTimeoutMs > 0L) {
                val createdScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
                    Thread(runnable, "LogDownloadTimer").apply { isDaemon = true }
                }
                scheduler = createdScheduler
                timer = createdScheduler
                createdScheduler.schedule(
                    { end(LogDownloadEndReason.TIMEOUT) },
                    sessionTimeoutMs,
                    TimeUnit.MILLISECONDS,
                )
            }

            Thread({ acceptLoop(boundSocket, createdWorkers) }, "LogDownloadAccept").apply {
                isDaemon = true
                start()
            }

            val port = boundSocket.localPort
            Log.i(TAG, "session start file=${sanitizeFileName(file.name)} port=$port")
            return port
        } catch (t: Throwable) {
            scheduler?.shutdownNow()
            timer = null
            workers?.shutdownNow()
            pool = null
            KeyPageHttp.closeQuietly(ss)
            serverSocket = null
            running.set(false)
            throw t
        }
    }

    /** Stops the server cleanly and invokes [onEnded] with [LogDownloadEndReason.CLOSED] at most once. */
    fun stop() {
        end(LogDownloadEndReason.CLOSED)
    }

    private fun end(reason: LogDownloadEndReason) {
        if (!ended.compareAndSet(false, true)) return
        running.set(false)
        KeyPageHttp.closeQuietly(serverSocket)
        val openSockets = activeSockets.toList()
        activeSockets.clear()
        for (s in openSockets) KeyPageHttp.closeQuietly(s)
        timer?.shutdownNow()
        Log.i(TAG, "session end reason=$reason")
        try {
            onEnded(reason)
        } finally {
            pool?.shutdownNow()
        }
    }

    private fun acceptLoop(ss: ServerSocket, workers: ExecutorService) {
        while (running.get()) {
            val client = try {
                ss.accept()
            } catch (_: IOException) {
                break
            }
            dispatchAccepted(client, workers)
        }
    }

    private fun dispatchAccepted(client: Socket, workers: ExecutorService) {
        activeSockets.add(client)
        if (!running.get()) {
            if (activeSockets.remove(client)) KeyPageHttp.closeQuietly(client)
            return
        }
        try {
            workers.execute { handleConnection(client) }
        } catch (_: RejectedExecutionException) {
            if (activeSockets.remove(client)) KeyPageHttp.closeQuietly(client)
        }
    }

    private fun handleConnection(socket: Socket) {
        var endAfterClose: LogDownloadEndReason? = null
        var writeWatchdog: java.util.concurrent.ScheduledFuture<*>? = null
        try {
            if (mode == LogDownloadMode.IMAGE_PREVIEW_PAGE) {
                writeWatchdog = runCatching {
                    timer?.schedule(
                        { KeyPageHttp.closeQuietly(socket) },
                        IMAGE_CONNECTION_TIMEOUT_MS,
                        TimeUnit.MILLISECONDS,
                    )
                }.getOrNull()
            }
            socket.soTimeout = readTimeoutMs
            val input = BufferedInputStream(socket.getInputStream())
            val deadlineNs = if (requestDeadlineMs > 0L) {
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestDeadlineMs)
            } else {
                Long.MAX_VALUE
            }
            endAfterClose = processRequest(socket, input, deadlineNs)
        } catch (_: IOException) {
            // Client disconnected or timed out reading request or receiving file.
        } finally {
            writeWatchdog?.cancel(false)
            activeSockets.remove(socket)
            KeyPageHttp.closeQuietly(socket)
        }
        if (endAfterClose != null) {
            end(endAfterClose)
        }
    }

    private fun processRequest(
        socket: Socket,
        input: BufferedInputStream,
        deadlineNs: Long,
    ): LogDownloadEndReason? {
        return when (val headResult = KeyPageHttp.readHead(socket, input, readTimeoutMs, deadlineNs)) {
            HeadReadResult.Empty -> null
            HeadReadResult.BadRequest -> {
                KeyPageHttp.respondEarly(socket, input, HTTP_BAD_REQUEST, "Bad Request", "Bad Request")
                null
            }
            HeadReadResult.HeadersTooLarge -> {
                KeyPageHttp.respondEarly(
                    socket,
                    input,
                    HTTP_HEADERS_TOO_LARGE,
                    "Request Header Fields Too Large",
                    "Headers Too Large",
                )
                null
            }
            is HeadReadResult.Parsed -> routeRequest(socket, headResult.head)
        }
    }

    private fun routeRequest(socket: Socket, head: HttpRequestHead): LogDownloadEndReason? {
        if (mode == LogDownloadMode.IMAGE_PREVIEW_PAGE) {
            return ImagePreviewHandler.route(
                socket = socket,
                head = head,
                file = file,
                token = token,
                wrongTokens = wrongTokens,
                copy = imagePreviewCopy,
            )
        }
        val method = head.method
        val path = head.path
        val logMethod = safeLogMethod(method)
        if (isInvalidPath(path)) {
            KeyPageHttp.respondPlain(socket, HTTP_NOT_FOUND, "Not Found", "Not Found")
            Log.i(TAG, "$logMethod other path -> $HTTP_NOT_FOUND")
            return null
        }

        if (method != "GET" && method != "HEAD") {
            KeyPageHttp.respondPlain(socket, HTTP_METHOD_NOT_ALLOWED, "Method Not Allowed", "Method Not Allowed")
            Log.i(TAG, "$logMethod -> $HTTP_METHOD_NOT_ALLOWED")
            return null
        }

        val supplied = path.removePrefix(LOG_PATH_PREFIX)
        if (!constantTimeEquals(supplied, token)) {
            KeyPageHttp.respondPlain(socket, HTTP_FORBIDDEN, "Forbidden", "Forbidden")
            Log.i(TAG, "$logMethod wrong token -> $HTTP_FORBIDDEN")
            return if (wrongTokens.incrementAndGet() >= MAX_WRONG_TOKENS) {
                LogDownloadEndReason.TOO_MANY_WRONG
            } else {
                null
            }
        }

        return serveLogFile(socket, includeBody = method == "GET")
    }

    private fun serveLogFile(socket: Socket, includeBody: Boolean): LogDownloadEndReason? {
        if (!file.isFile || !file.canRead()) {
            KeyPageHttp.respondPlain(socket, HTTP_NOT_FOUND, "Not Found", "Not Found")
            return null
        }

        if (includeBody) {
            val acquired = synchronized(downloadLock) {
                if (completedDownloads + inFlight >= maxDownloads) {
                    false
                } else {
                    inFlight++
                    true
                }
            }
            if (!acquired) {
                KeyPageHttp.respondPlain(socket, HTTP_GONE, "Gone", "Already downloaded")
                return null
            }
        }

        var completed = false
        var reachedLimit = false
        try {
            completed = writeLogResponse(file, socket, includeBody)
        } finally {
            if (includeBody) {
                reachedLimit = synchronized(downloadLock) {
                    inFlight--
                    if (completed) {
                        completedDownloads++
                        completedDownloads >= maxDownloads
                    } else {
                        false
                    }
                }
            }
        }
        return if (reachedLimit) LogDownloadEndReason.DOWNLOADED else null
    }

    companion object {
        internal const val DEFAULT_BIND_HOST = "127.0.0.1"
        internal const val TAG = "LogDownloadServer"
        private const val TOKEN_BYTES = 16
        private const val LOG_PATH_PREFIX = "/log/"
        internal const val CARD_PATH_PREFIX = "/card/"
        internal const val LOG_WORKER_THREADS = 2
        internal const val LOG_WAIT_QUEUE_CAPACITY = 4
        internal const val IMAGE_WORKER_THREADS = 4
        internal const val IMAGE_WAIT_QUEUE_CAPACITY = 8
        private const val BACKLOG = 8
        internal const val MAX_WRONG_TOKENS = 5
        private const val STREAM_CHUNK_BYTES = 8 * 1024
        private const val DEFAULT_SESSION_TIMEOUT_MS = 300_000L
        private const val DEFAULT_MAX_DOWNLOADS = 1
        private const val DEFAULT_READ_TIMEOUT_MS = 5_000
        private const val DEFAULT_REQUEST_DEADLINE_MS = 10_000L
        private const val IMAGE_CONNECTION_TIMEOUT_MS = 30_000L
        private const val FALLBACK_FILENAME = "bydmate.log"

        internal const val HTTP_OK = 200
        private const val HTTP_BAD_REQUEST = 400
        internal const val HTTP_FORBIDDEN = 403
        internal const val HTTP_NOT_FOUND = 404
        internal const val HTTP_METHOD_NOT_ALLOWED = 405
        private const val HTTP_GONE = 410
        private const val HTTP_HEADERS_TOO_LARGE = 431

        private val INVALID_FILENAME_CHARS = Regex("""[^A-Za-z0-9._-]""")
        private val secureRandom = SecureRandom()

        private fun generateToken(): String {
            val bytes = ByteArray(TOKEN_BYTES)
            secureRandom.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        internal fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

        internal fun hasTraversalMarkers(path: String): Boolean =
            path.contains("..") || path.contains('\\') || path.contains("%2e", ignoreCase = true)

        private fun isInvalidPath(path: String): Boolean {
            if (hasTraversalMarkers(path)) return true
            if (!path.startsWith(LOG_PATH_PREFIX)) return true
            val tokenPart = path.removePrefix(LOG_PATH_PREFIX)
            return tokenPart.isEmpty() || tokenPart.contains('/')
        }

        internal fun sanitizeFileName(rawName: String, fallback: String = FALLBACK_FILENAME): String = rawName
            .replace(INVALID_FILENAME_CHARS, "_")
            .trim('.')
            .trim()
            .ifEmpty { fallback }

        internal fun safeLogMethod(method: String): String = when (method) {
            "GET", "HEAD" -> method
            else -> "other"
        }

        private fun writeLogResponse(file: File, socket: Socket, includeBody: Boolean): Boolean {
            val fileLength = file.length()
            val safeName = sanitizeFileName(file.name)
            val headers = buildString {
                append("HTTP/1.1 ").append(HTTP_OK).append(" OK\r\n")
                append("Content-Type: text/plain; charset=utf-8\r\n")
                append("Content-Length: ").append(fileLength).append("\r\n")
                append("Content-Disposition: attachment; filename=\"").append(safeName).append("\"\r\n")
                append("Connection: close\r\n")
                append("Cache-Control: no-store\r\n")
                append("Referrer-Policy: no-referrer\r\n")
                append("\r\n")
            }.toByteArray(Charsets.US_ASCII)

            val out = socket.getOutputStream()
            out.write(headers)
            val completed = if (includeBody) {
                val writtenBytes = streamFileBounded(file, fileLength, out)
                writtenBytes == fileLength
            } else {
                true
            }
            out.flush()
            Log.i(
                TAG,
                "${if (includeBody) "GET" else "HEAD"} token ok -> $HTTP_OK bytes=$fileLength completed=$completed",
            )
            return completed
        }

        @JvmName("streamFileBounded")
        internal fun streamFileBounded(file: File, maxBytes: Long, out: OutputStream): Long {
            var written = 0L
            FileInputStream(file).use { fis ->
                val chunk = ByteArray(STREAM_CHUNK_BYTES)
                while (written < maxBytes) {
                    val toRead = minOf(chunk.size.toLong(), maxBytes - written).toInt()
                    val n = fis.read(chunk, 0, toRead)
                    if (n <= 0) break
                    out.write(chunk, 0, n)
                    written += n
                }
            }
            return written
        }
    }
}

private fun createDownloadWorkerPool(mode: LogDownloadMode): ThreadPoolExecutor {
    val isImage = mode == LogDownloadMode.IMAGE_PREVIEW_PAGE
    val workerCount = if (isImage) LogDownloadServer.IMAGE_WORKER_THREADS else LogDownloadServer.LOG_WORKER_THREADS
    val queueCapacity = if (isImage) {
        LogDownloadServer.IMAGE_WAIT_QUEUE_CAPACITY
    } else {
        LogDownloadServer.LOG_WAIT_QUEUE_CAPACITY
    }
    return ThreadPoolExecutor(
        workerCount,
        workerCount,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(queueCapacity),
        { runnable -> Thread(runnable, "LogDownloadWorker").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
}

private enum class CardRouteKind {
    PREVIEW_HTML,
    INLINE_PNG,
    ATTACHMENT_PNG,
}

private data class ParsedCardRoute(
    val tokenPart: String,
    val kind: CardRouteKind,
)

private object ImagePreviewHandler {
    private const val FALLBACK_PNG_FILENAME = "BYDMate-2026.png"

    @Suppress("LongParameterList") // request routing context plus localized preview copy
    fun route(
        socket: Socket,
        head: HttpRequestHead,
        file: File,
        token: String,
        wrongTokens: AtomicInteger,
        copy: ImagePreviewCopy,
    ): LogDownloadEndReason? {
        val logMethod = LogDownloadServer.safeLogMethod(head.method)
        val parsed = parseRoute(head.path)
        if (parsed == null) {
            KeyPageHttp.respondPlain(socket, LogDownloadServer.HTTP_NOT_FOUND, "Not Found", "Not Found")
            Log.i(LogDownloadServer.TAG, "$logMethod card other path -> ${LogDownloadServer.HTTP_NOT_FOUND}")
            return null
        }

        if (head.method != "GET" && head.method != "HEAD") {
            KeyPageHttp.respondPlain(
                socket,
                LogDownloadServer.HTTP_METHOD_NOT_ALLOWED,
                "Method Not Allowed",
                "Method Not Allowed",
            )
            Log.i(LogDownloadServer.TAG, "$logMethod card -> ${LogDownloadServer.HTTP_METHOD_NOT_ALLOWED}")
            return null
        }

        if (!LogDownloadServer.constantTimeEquals(parsed.tokenPart, token)) {
            KeyPageHttp.respondPlain(socket, LogDownloadServer.HTTP_FORBIDDEN, "Forbidden", "Forbidden")
            Log.i(LogDownloadServer.TAG, "$logMethod card wrong token -> ${LogDownloadServer.HTTP_FORBIDDEN}")
            return if (wrongTokens.incrementAndGet() >= LogDownloadServer.MAX_WRONG_TOKENS) {
                LogDownloadEndReason.TOO_MANY_WRONG
            } else {
                null
            }
        }

        if (!file.isFile || !file.canRead()) {
            KeyPageHttp.respondPlain(socket, LogDownloadServer.HTTP_NOT_FOUND, "Not Found", "Not Found")
            return null
        }

        val includeBody = head.method == "GET"
        val safeName = LogDownloadServer.sanitizeFileName(file.name, FALLBACK_PNG_FILENAME)
        when (parsed.kind) {
            CardRouteKind.PREVIEW_HTML -> writeHtmlPreview(socket, token, safeName, copy, includeBody)
            CardRouteKind.INLINE_PNG -> writePngResponse(socket, file, safeName, "inline", includeBody)
            CardRouteKind.ATTACHMENT_PNG -> writePngResponse(socket, file, safeName, "attachment", includeBody)
        }
        return null
    }

    private fun parseRoute(path: String): ParsedCardRoute? {
        if (LogDownloadServer.hasTraversalMarkers(path)) return null
        if (!path.startsWith(LogDownloadServer.CARD_PATH_PREFIX)) return null
        val rest = path.removePrefix(LogDownloadServer.CARD_PATH_PREFIX)
        if (rest.isEmpty()) return null
        val parts = rest.split('/')
        val tokenPart = parts[0]
        if (tokenPart.isEmpty()) return null
        return when {
            parts.size == 1 -> ParsedCardRoute(tokenPart, CardRouteKind.PREVIEW_HTML)
            parts.size == 2 && parts[1] == "image.png" -> ParsedCardRoute(tokenPart, CardRouteKind.INLINE_PNG)
            parts.size == 2 && parts[1] == "download" -> ParsedCardRoute(tokenPart, CardRouteKind.ATTACHMENT_PNG)
            else -> null
        }
    }

    private fun writeHtmlPreview(
        socket: Socket,
        token: String,
        safeName: String,
        copy: ImagePreviewCopy,
        includeBody: Boolean,
    ) {
        val imageUrl = "${LogDownloadServer.CARD_PATH_PREFIX}$token/image.png"
        val downloadUrl = "${LogDownloadServer.CARD_PATH_PREFIX}$token/download"
        val escapedLang = escapeHtml(copy.langTag.ifBlank { "ru" })
        val escapedTitle = escapeHtml(copy.title)
        val escapedSaveBtn = escapeHtml(copy.saveButtonLabel)
        val escapedSaveHint = escapeHtml(copy.saveHint)
        val html = """
            <!doctype html>
            <html lang="$escapedLang">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>$escapedTitle</title>
            <style>
            *{box-sizing:border-box}body{margin:0;min-height:100vh;background:#071311;color:#eaf4f1;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;display:flex;justify-content:center;padding:18px 14px 28px}
            .wrap{width:100%;max-width:440px;display:flex;flex-direction:column;align-items:center;gap:14px}
            img{width:100%;height:auto;border-radius:16px;box-shadow:0 16px 40px rgba(0,0,0,.55);display:block}
            .btn{display:block;width:100%;text-align:center;text-decoration:none;background:#a3e635;color:#061a17;font-weight:700;font-size:16px;padding:14px 18px;border-radius:12px}
            .hint{margin:0;font-size:13px;line-height:1.45;color:#93b5ac;text-align:center}
            </style>
            </head>
            <body>
            <main class="wrap">
            <img src="$imageUrl" alt="$escapedTitle">
            <a class="btn" href="$downloadUrl" download="$safeName">$escapedSaveBtn</a>
            <p class="hint">$escapedSaveHint</p>
            </main>
            </body>
            </html>
        """.trimIndent()
        val bodyBytes = html.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(LogDownloadServer.HTTP_OK).append(" OK\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        val out = socket.getOutputStream()
        out.write(headers)
        if (includeBody) out.write(bodyBytes)
        out.flush()
    }

    private fun escapeHtml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    private fun writePngResponse(
        socket: Socket,
        file: File,
        safeName: String,
        disposition: String,
        includeBody: Boolean,
    ) {
        val fileLength = file.length()
        val headers = buildString {
            append("HTTP/1.1 ").append(LogDownloadServer.HTTP_OK).append(" OK\r\n")
            append("Content-Type: image/png\r\n")
            append("Content-Length: ").append(fileLength).append("\r\n")
            append("Content-Disposition: ").append(disposition).append("; filename=\"").append(safeName).append("\"\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        val out = socket.getOutputStream()
        out.write(headers)
        if (includeBody) {
            LogDownloadServer.streamFileBounded(file, fileLength, out)
        }
        out.flush()
    }
}
