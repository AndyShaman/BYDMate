package com.bydmate.app.keypage

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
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

/**
 * Tiny single-session HTTP/1.1 server bound to [bindHost] on an ephemeral port so the driver
 * can scan a QR code and enter an API key from a phone on the same Wi-Fi or hotspot.
 */
@Suppress("LongParameterList")
class KeyPageServer(
    private val slot: KeySlot,
    private val onSubmit: suspend (KeySubmission) -> KeyDecision,
    private val onEnded: (EndReason) -> Unit,
    private val sessionTimeoutMs: Long = DEFAULT_SESSION_TIMEOUT_MS,
    private val decisionTimeoutMs: Long = DEFAULT_DECISION_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val texts: KeyPageTexts = KeyPageTexts(),
    private val requestDeadlineMs: Long = DEFAULT_REQUEST_DEADLINE_MS,
    private val bindHost: String = DEFAULT_BIND_HOST,
) {
    val token: String = generateToken()

    private val running = AtomicBoolean(false)
    private val ended = AtomicBoolean(false)
    private val wrongTokens = AtomicInteger(0)
    private val submitState = AtomicInteger(SUBMIT_IDLE)
    private val submitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var pool: ExecutorService? = null

    @Volatile
    private var timer: ScheduledExecutorService? = null

    val isRunning: Boolean
        get() = running.get()

    /** Starts listening on an ephemeral port and returns the bound port number. */
    @Suppress("TooGenericExceptionCaught") // clean up socket and executors on any startup failure before rethrowing
    fun start(): Int {
        check(running.compareAndSet(false, true)) { "KeyPageServer is already running" }
        var ss: ServerSocket? = null
        var workers: ThreadPoolExecutor? = null
        var scheduler: ScheduledExecutorService? = null
        try {
            val boundSocket = ServerSocket()
            ss = boundSocket
            boundSocket.bind(InetSocketAddress(InetAddress.getByName(bindHost), 0), BACKLOG)
            serverSocket = boundSocket

            val createdWorkers = ThreadPoolExecutor(
                WORKER_THREADS,
                WORKER_THREADS,
                0L,
                TimeUnit.MILLISECONDS,
                ArrayBlockingQueue(WAIT_QUEUE_CAPACITY),
                { runnable -> Thread(runnable, "KeyPageWorker").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy(),
            )
            workers = createdWorkers
            pool = createdWorkers

            if (sessionTimeoutMs > 0L) {
                val createdScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
                    Thread(runnable, "KeyPageTimer").apply { isDaemon = true }
                }
                scheduler = createdScheduler
                timer = createdScheduler
                createdScheduler.schedule({ end(EndReason.TIMEOUT) }, sessionTimeoutMs, TimeUnit.MILLISECONDS)
            }

            Thread({ acceptLoop(boundSocket, createdWorkers) }, "KeyPageAccept").apply {
                isDaemon = true
                start()
            }

            val port = boundSocket.localPort
            Log.i(TAG, "session start slot=$slot port=$port")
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

    /** Stops the server cleanly and invokes [onEnded] with [EndReason.CLOSED] if not already ended. */
    fun stop() {
        end(EndReason.CLOSED)
    }

    private fun end(reason: EndReason) {
        if (!ended.compareAndSet(false, true)) return
        running.set(false)
        KeyPageHttp.closeQuietly(serverSocket)
        val openSockets = activeSockets.toList()
        activeSockets.clear()
        for (s in openSockets) KeyPageHttp.closeQuietly(s)
        timer?.shutdownNow()
        submitScope.cancel()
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
        var endAfterClose: EndReason? = null
        try {
            socket.soTimeout = readTimeoutMs
            val input = BufferedInputStream(socket.getInputStream())
            val deadlineNs = if (requestDeadlineMs > 0L) {
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestDeadlineMs)
            } else {
                Long.MAX_VALUE
            }
            endAfterClose = processRequest(socket, input, deadlineNs)
        } catch (_: IOException) {
            // Client disconnected or timed out reading request.
        } finally {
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
    ): EndReason? {
        return when (val headResult = KeyPageHttp.readHead(socket, input, readTimeoutMs, deadlineNs)) {
            HeadReadResult.Empty -> null
            HeadReadResult.BadRequest -> {
                KeyPageHttp.respondEarly(socket, input, HTTP_BAD_REQUEST, "Bad Request", "Bad Request")
                Log.i(TAG, "? other path -> $HTTP_BAD_REQUEST")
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
                Log.i(TAG, "? other path -> $HTTP_HEADERS_TOO_LARGE")
                null
            }
            is HeadReadResult.Parsed -> routeRequest(socket, input, headResult.head, deadlineNs)
        }
    }

    private fun routeRequest(
        socket: Socket,
        input: BufferedInputStream,
        head: HttpRequestHead,
        deadlineNs: Long,
    ): EndReason? {
        val method = head.method
        val logMethod = safeLogMethod(method)
        val path = head.path
        if (!path.startsWith(TOKEN_PATH_PREFIX)) {
            KeyPageHttp.respondPlain(socket, HTTP_NOT_FOUND, "Not Found", "Not Found")
            Log.i(TAG, "$logMethod other path -> $HTTP_NOT_FOUND")
            return null
        }

        val supplied = path.removePrefix(TOKEN_PATH_PREFIX)
        if (!constantTimeEquals(supplied, token)) {
            KeyPageHttp.respondPlain(socket, HTTP_NOT_FOUND, "Not Found", "Not Found")
            Log.i(TAG, "$logMethod wrong token -> $HTTP_NOT_FOUND")
            val isCounted = method == "GET" || method == "POST"
            return if (isCounted && wrongTokens.incrementAndGet() >= MAX_WRONG_TOKENS) {
                EndReason.TOO_MANY_WRONG
            } else {
                null
            }
        }

        return when (method) {
            "GET" -> {
                KeyPageHttp.respondHtml(socket, KeyPageHtml.renderForm(slot, texts))
                Log.i(TAG, "GET token ok -> $HTTP_OK")
                null
            }
            "POST" -> handlePost(socket, input, head, deadlineNs)
            else -> {
                KeyPageHttp.respondPlain(socket, HTTP_METHOD_NOT_ALLOWED, "Method Not Allowed", "Method Not Allowed")
                Log.i(TAG, "$logMethod token ok -> $HTTP_METHOD_NOT_ALLOWED")
                null
            }
        }
    }

    private fun handlePost(
        socket: Socket,
        input: BufferedInputStream,
        head: HttpRequestHead,
        deadlineNs: Long,
    ): EndReason? {
        if (!isOriginAllowed(head)) {
            KeyPageHttp.respondEarly(socket, input, HTTP_FORBIDDEN, "Forbidden", "Forbidden")
            Log.i(TAG, "POST origin mismatch -> $HTTP_FORBIDDEN")
            return null
        }
        if (!isFormContentTypeAllowed(head)) {
            KeyPageHttp.respondEarly(
                socket,
                input,
                HTTP_UNSUPPORTED_MEDIA_TYPE,
                "Unsupported Media Type",
                "Unsupported Media Type",
            )
            Log.i(TAG, "POST unsupported content-type -> $HTTP_UNSUPPORTED_MEDIA_TYPE")
            return null
        }

        val rawLen = head.headers["content-length"]
        if (rawLen == null) {
            KeyPageHttp.respondEarly(socket, input, HTTP_LENGTH_REQUIRED, "Length Required", "Length Required")
            Log.i(TAG, "POST token ok -> $HTTP_LENGTH_REQUIRED")
            return null
        }
        val contentLength = rawLen.toIntOrNull()
        if (contentLength == null || contentLength < 0) {
            KeyPageHttp.respondEarly(socket, input, HTTP_BAD_REQUEST, "Bad Request", "Bad Request")
            Log.i(TAG, "POST token ok -> $HTTP_BAD_REQUEST")
            return null
        }
        if (contentLength > KeyPageHttp.MAX_BODY_BYTES) {
            KeyPageHttp.respondEarly(socket, input, HTTP_PAYLOAD_TOO_LARGE, "Payload Too Large", "Payload Too Large")
            Log.i(TAG, "POST token ok -> $HTTP_PAYLOAD_TOO_LARGE")
            return null
        }

        val body = KeyPageHttp.readExactBody(socket, input, contentLength, readTimeoutMs, deadlineNs)
        if (body == null) {
            KeyPageHttp.respondPlain(socket, HTTP_BAD_REQUEST, "Bad Request", "Bad Request")
            Log.i(TAG, "POST token ok -> $HTTP_BAD_REQUEST")
            return null
        }

        val fields = KeyFormValidator.parseUrlEncoded(body)
        val reflectedUrl = fields["url"].orEmpty().trim()
        val reflectedModel = fields["model"].orEmpty().trim()
        val validated = KeyFormValidator.validate(slot, fields)
        val submission = validated.getOrElse { err ->
            val message = (err as? KeyFormException)?.let { texts.messageFor(it.error) } ?: texts.errorEmpty
            KeyPageHttp.respondHtml(socket, KeyPageHtml.renderForm(slot, texts, message, reflectedUrl, reflectedModel))
            Log.i(TAG, "POST token ok -> $HTTP_OK")
            return null
        }

        return awaitDecisionAndRespond(socket, submission)
    }

    private fun awaitDecisionAndRespond(socket: Socket, submission: KeySubmission): EndReason? {
        if (!submitState.compareAndSet(SUBMIT_IDLE, SUBMIT_IN_FLIGHT)) {
            val body = if (submitState.get() == SUBMIT_ACCEPTED) {
                "Already accepted"
            } else {
                "Submission already in progress"
            }
            KeyPageHttp.respondPlain(socket, HTTP_CONFLICT, "Conflict", body)
            Log.i(TAG, "POST token ok -> $HTTP_CONFLICT")
            return null
        }

        var holdsSlot = true
        var accepted = false
        return try {
            val deferred = submitScope.async {
                withTimeout(decisionTimeoutMs) {
                    onSubmit(submission)
                }
            }
            val decision = try {
                runBlocking { deferred.await() }
            } catch (_: TimeoutCancellationException) {
                KeyPageHttp.respondHtml(
                    socket,
                    KeyPageHtml.renderForm(slot, texts, texts.errorTimeout, submission.baseUrl, submission.model),
                )
                Log.i(TAG, "POST token ok -> $HTTP_OK")
                return null
            } catch (_: CancellationException) {
                return null
            }

            when (decision) {
                is KeyDecision.Accepted -> {
                    accepted = true
                    holdsSlot = false
                    submitState.set(SUBMIT_ACCEPTED)
                    try {
                        KeyPageHttp.respondHtml(socket, KeyPageHtml.renderAccepted(texts, decision.message))
                        Log.i(TAG, "POST token ok -> $HTTP_OK")
                    } catch (_: IOException) {
                        Log.i(TAG, "POST token ok -> accepted (client closed)")
                    }
                    EndReason.ACCEPTED
                }
                is KeyDecision.Rejected -> {
                    KeyPageHttp.respondHtml(
                        socket,
                        KeyPageHtml.renderForm(slot, texts, decision.message, submission.baseUrl, submission.model),
                    )
                    Log.i(TAG, "POST token ok -> $HTTP_OK")
                    null
                }
            }
        } finally {
            if (holdsSlot && !accepted) {
                submitState.compareAndSet(SUBMIT_IN_FLIGHT, SUBMIT_IDLE)
            }
        }
    }

    companion object {
        internal const val DEFAULT_BIND_HOST = "127.0.0.1"
        private const val TAG = "KeyPageServer"
        private const val TOKEN_BYTES = 16
        private const val TOKEN_PATH_PREFIX = "/k/"
        private const val WORKER_THREADS = 4
        private const val WAIT_QUEUE_CAPACITY = 4
        private const val BACKLOG = 16
        private const val MAX_WRONG_TOKENS = 20
        private const val DEFAULT_SESSION_TIMEOUT_MS = 600_000L
        private const val DEFAULT_DECISION_TIMEOUT_MS = 20_000L
        private const val DEFAULT_READ_TIMEOUT_MS = 5_000
        private const val DEFAULT_REQUEST_DEADLINE_MS = 10_000L
        private const val HTTP_DEFAULT_PORT = 80

        private const val SUBMIT_IDLE = 0
        private const val SUBMIT_IN_FLIGHT = 1
        private const val SUBMIT_ACCEPTED = 2

        private const val HTTP_OK = 200
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_METHOD_NOT_ALLOWED = 405
        private const val HTTP_CONFLICT = 409
        private const val HTTP_LENGTH_REQUIRED = 411
        private const val HTTP_PAYLOAD_TOO_LARGE = 413
        private const val HTTP_UNSUPPORTED_MEDIA_TYPE = 415
        private const val HTTP_HEADERS_TOO_LARGE = 431
        private const val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded"

        private val secureRandom = SecureRandom()

        private fun isFormContentTypeAllowed(head: HttpRequestHead): Boolean {
            val raw = head.headers["content-type"]?.trim()
            if (raw.isNullOrEmpty()) return true
            val mediaType = raw.substringBefore(';').trim()
            return mediaType.equals(FORM_CONTENT_TYPE, ignoreCase = true)
        }

        private fun isOriginAllowed(head: HttpRequestHead): Boolean {
            val rawOrigin = head.headers["origin"]?.trim()
            if (rawOrigin.isNullOrEmpty() || rawOrigin.equals("null", ignoreCase = true)) return true
            val rawHost = head.headers["host"]?.trim()
            if (rawHost.isNullOrEmpty()) return false
            val origin = parseHttpOrigin(rawOrigin) ?: return false
            val expected = parseHttpOrigin("http://$rawHost") ?: return false
            return origin == expected
        }

        private fun parseHttpOrigin(rawUri: String): Pair<String, Int>? {
            val uri = runCatching { URI(rawUri) }.getOrNull() ?: return null
            if (!isBareOriginUri(uri)) return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            val host = uri.host?.lowercase(Locale.ROOT)
            if (scheme != "http" || host == null) return null
            val port = if (uri.port == -1) HTTP_DEFAULT_PORT else uri.port
            return host to port
        }

        private fun isBareOriginUri(uri: URI): Boolean =
            uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawFragment == null && uri.rawUserInfo == null

        private fun safeLogMethod(method: String): String = when (method) {
            "GET", "POST" -> method
            else -> "other"
        }

        private fun generateToken(): String {
            val bytes = ByteArray(TOKEN_BYTES)
            secureRandom.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        private fun constantTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }
}
