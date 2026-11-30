package com.hudcinema.sender

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight loopback-only HTTP/1.1 + non-blocking RFC 6455 WebSocket server (127.0.0.1):
 * - /sender_engine.html & /peerjs.min.js from app assets (same-origin Secure Context)
 * - /video directly from Android ContentResolver URI with full HTTP 206 Range seeking
 * - /subtitle directly from Android ContentResolver URI
 * - ws://127.0.0.1:<port>/screen (latest-frame conflated binary JPEG stream, never blocks capture!)
 * - ws://127.0.0.1:<port>/audio  (bounded-queue binary 48kHz PCM stream, never blocks AudioRecord!)
 */
class LocalMediaServer(private val appContext: Context) {

    @Volatile
    var videoUri: Uri? = null

    @Volatile
    var videoFileName: String = ""

    @Volatile
    var subtitleUri: Uri? = null

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private var executor: ExecutorService? = null

    private val screenClients = CopyOnWriteArrayList<AsyncWsClient>()
    private val audioClients = CopyOnWriteArrayList<AsyncWsClient>()

    var port: Int = 0
        private set

    fun start(): Int {
        if (running.get() && port > 0) return port
        val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        port = socket.localPort
        running.set(true)

        val pool = Executors.newCachedThreadPool()
        executor = pool
        pool.execute {
            while (running.get()) {
                try {
                    val client = socket.accept()
                    pool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
        return port
    }

    fun stop() {
        running.set(false)
        closeAllWs(screenClients)
        closeAllWs(audioClients)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        executor?.shutdownNow()
        executor = null
        port = 0
    }

    fun broadcastScreenFrame(jpegBytes: ByteArray) {
        if (screenClients.isEmpty()) return
        for (client in screenClients) {
            if (!client.enqueueLatest(jpegBytes)) {
                screenClients.remove(client)
                client.close()
            }
        }
    }

    fun broadcastAudioChunk(pcmBytes: ByteArray) {
        if (audioClients.isEmpty()) return
        for (client in audioClients) {
            if (!client.enqueueBounded(pcmBytes)) {
                audioClients.remove(client)
                client.close()
            }
        }
    }

    private fun closeAllWs(clients: CopyOnWriteArrayList<AsyncWsClient>) {
        for (client in clients) {
            client.close()
        }
        clients.clear()
    }

    private fun handleClient(socket: Socket) {
        var keepOpenForWs = false
        try {
            socket.soTimeout = 15_000
            val reader = BufferedReader(InputStreamReader(BufferedInputStream(socket.getInputStream())))
            val requestLine = reader.readLine() ?: return
            val tokens = requestLine.split(" ")
            if (tokens.size < 2) return
            val method = tokens[0].uppercase()
            val rawPath = tokens[1]
            val path = rawPath.substringBefore("?")

            val headers = HashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            val wsKey = headers["sec-websocket-key"]
            if (!wsKey.isNullOrBlank() && (path == "/screen" || path == "/audio")) {
                if (upgradeWebSocket(socket, wsKey, path)) {
                    keepOpenForWs = true
                }
                return
            }

            val out = socket.getOutputStream()
            when (path) {
                "/", "/sender_engine.html" -> serveAsset(out, "sender_engine.html", "text/html; charset=utf-8", method == "HEAD")
                "/peerjs.min.js" -> serveAsset(out, "peerjs.min.js", "application/javascript; charset=utf-8", method == "HEAD")
                "/video" -> serveVideo(out, headers["range"], method == "HEAD")
                "/subtitle" -> serveSubtitle(out, method == "HEAD")
                else -> sendSimpleResponse(out, 404, "Not Found", "text/plain", "Not Found".toByteArray())
            }
        } catch (_: Exception) {
            // Socket close / broken pipe on seek abort is normal for HTML5 <video>
        } finally {
            if (!keepOpenForWs) {
                try { socket.close() } catch (_: Exception) {}
            }
        }
    }

    private fun upgradeWebSocket(socket: Socket, wsKey: String, path: String): Boolean {
        return try {
            socket.soTimeout = 0
            socket.tcpNoDelay = true
            val sha1 = MessageDigest.getInstance("SHA-1")
                .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.UTF_8))
            val accept = Base64.encodeToString(sha1, Base64.NO_WRAP)
            val handshake = buildString {
                append("HTTP/1.1 101 Switching Protocols\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Accept: $accept\r\n\r\n")
            }
            val out = socket.getOutputStream()
            out.write(handshake.toByteArray(Charsets.US_ASCII))
            out.flush()

            val isScreen = path == "/screen"
            val client = AsyncWsClient(socket, out, conflateLatest = isScreen)
            val list = if (isScreen) screenClients else audioClients
            closeAllWs(list)
            list.add(client)
            client.startSenderLoop(executor)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Non-blocking WebSocket client:
     * - For video (/screen): conflates into a single AtomicReference slot so slow writes drop old frames
     *   instead of blocking ImageReader or building up latency.
     * - For audio (/audio): bounded ring queue (max 6 chunks ~480ms) dropping oldest on overflow.
     */
    private class AsyncWsClient(
        private val socket: Socket,
        private val out: OutputStream,
        private val conflateLatest: Boolean
    ) {
        private val closed = AtomicBoolean(false)
        private val latestFrame = AtomicReference<ByteArray?>(null)
        private val frameSignal = Semaphore(0)
        private val audioQueue = ArrayBlockingQueue<ByteArray>(6)

        fun startSenderLoop(pool: ExecutorService?) {
            pool?.execute {
                try {
                    while (!closed.get() && !socket.isClosed) {
                        val payload = if (conflateLatest) {
                            frameSignal.acquire()
                            latestFrame.getAndSet(null)
                        } else {
                            audioQueue.take()
                        }
                        if (payload == null) continue
                        if (!writeBinaryFrame(payload)) break
                    }
                } catch (_: Exception) {
                    // Interrupted or disconnected
                } finally {
                    close()
                }
            }
        }

        fun enqueueLatest(payload: ByteArray): Boolean {
            if (closed.get() || socket.isClosed) return false
            val prev = latestFrame.getAndSet(payload)
            if (prev == null) {
                frameSignal.release()
            }
            return true
        }

        fun enqueueBounded(payload: ByteArray): Boolean {
            if (closed.get() || socket.isClosed) return false
            if (!audioQueue.offer(payload)) {
                audioQueue.poll()
                audioQueue.offer(payload)
            }
            return true
        }

        private fun writeBinaryFrame(payload: ByteArray): Boolean {
            return try {
                val len = payload.size
                out.write(0x82) // FIN + Binary opcode
                when {
                    len <= 125 -> out.write(len)
                    len <= 65535 -> {
                        out.write(126)
                        out.write((len shr 8) and 0xFF)
                        out.write(len and 0xFF)
                    }
                    else -> {
                        out.write(127)
                        val l = len.toLong()
                        for (shift in 56 downTo 0 step 8) {
                            out.write(((l ushr shift) and 0xFFL).toInt())
                        }
                    }
                }
                out.write(payload)
                out.flush()
                true
            } catch (_: Exception) {
                false
            }
        }

        fun close() {
            if (closed.compareAndSet(false, true)) {
                frameSignal.release()
                audioQueue.clear()
                try { socket.close() } catch (_: Exception) {}
            }
        }
    }

    private fun serveAsset(out: OutputStream, assetName: String, mime: String, headOnly: Boolean) {
        val bytes = appContext.assets.open(assetName).use { it.readBytes() }
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $mime\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray())
        if (!headOnly) {
            out.write(bytes)
        }
        out.flush()
    }

    private fun serveSubtitle(out: OutputStream, headOnly: Boolean) {
        val uri = subtitleUri
        if (uri == null) {
            sendSimpleResponse(out, 404, "Not Found", "text/plain", ByteArray(0))
            return
        }
        val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray())
        if (!headOnly) {
            out.write(bytes)
        }
        out.flush()
    }

    private fun serveVideo(out: OutputStream, rangeHeader: String?, headOnly: Boolean) {
        val uri = videoUri
        if (uri == null) {
            sendSimpleResponse(out, 404, "Not Found", "text/plain", ByteArray(0))
            return
        }

        val mime = resolveVideoMime(uri, videoFileName)
        val pfd = appContext.contentResolver.openFileDescriptor(uri, "r")
        if (pfd == null) {
            sendSimpleResponse(out, 500, "Internal Server Error", "text/plain", ByteArray(0))
            return
        }

        pfd.use { descriptor ->
            val fileSize = descriptor.statSize
            if (fileSize <= 0L) {
                sendSimpleResponse(out, 500, "Unknown Size", "text/plain", ByteArray(0))
                return
            }

            var start = 0L
            var end = fileSize - 1L
            var isPartial = false

            if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
                isPartial = true
                val spec = rangeHeader.removePrefix("bytes=").substringBefore(",").trim()
                val dash = spec.indexOf('-')
                if (dash == 0) {
                    val suffix = spec.substring(1).toLongOrNull() ?: 0L
                    start = (fileSize - suffix).coerceAtLeast(0L)
                } else if (dash > 0) {
                    start = spec.substring(0, dash).toLongOrNull() ?: 0L
                    val endStr = spec.substring(dash + 1)
                    if (endStr.isNotEmpty()) {
                        end = (endStr.toLongOrNull() ?: (fileSize - 1L)).coerceAtMost(fileSize - 1L)
                    }
                }
            }

            if (start >= fileSize || start > end) {
                val resp = buildString {
                    append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                    append("Content-Range: bytes */$fileSize\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(resp.toByteArray())
                out.flush()
                return
            }

            val contentLength = (end - start) + 1L
            val header = buildString {
                if (isPartial) {
                    append("HTTP/1.1 206 Partial Content\r\n")
                    append("Content-Range: bytes $start-$end/$fileSize\r\n")
                } else {
                    append("HTTP/1.1 200 OK\r\n")
                }
                append("Content-Type: $mime\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Length: $contentLength\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("Cache-Control: no-store\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(header.toByteArray())
            out.flush()

            if (headOnly) return

            FileInputStream(descriptor.fileDescriptor).use { fis ->
                fis.channel.position(start)
                val buffer = ByteArray(64 * 1024)
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = fis.read(buffer, 0, toRead)
                    if (read == -1) break
                    out.write(buffer, 0, read)
                    remaining -= read
                }
                out.flush()
            }
        }
    }

    private fun resolveVideoMime(uri: Uri, name: String): String {
        val resolverType = appContext.contentResolver.getType(uri)
        if (!resolverType.isNullOrBlank() && resolverType.startsWith("video/")) {
            return resolverType
        }
        val lower = name.lowercase()
        return when {
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".mkv") -> "video/x-matroska"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".m4v") -> "video/mp4"
            else -> "video/mp4"
        }
    }

    private fun sendSimpleResponse(
        out: OutputStream,
        code: Int,
        reason: String,
        mime: String,
        body: ByteArray
    ) {
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $mime\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray())
        out.write(body)
        out.flush()
    }

    companion object {
        fun queryDisplayName(context: Context, uri: Uri): String {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return c.getString(idx) ?: "Video"
                }
            }
            return uri.lastPathSegment?.substringAfterLast('/') ?: "Video"
        }
    }
}
