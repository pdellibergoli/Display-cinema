package com.hudcinema.sender

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import kotlin.random.Random

data class YouTubeLinkInfo(
    val videoId: String,
    val startSeconds: Int = 0
)

data class StreamUiState(
    val pin: String = "----",
    val statusLevel: String = "connecting", // "connecting" | "ready" | "error"
    val statusText: String = "Avvio motore P2P...",
    val videoName: String = "",
    val subtitleName: String = "",
    val subtitleCount: Int = 0,
    val title: String = "",
    val currentTimeSec: Double = 0.0,
    val durationSec: Double = 0.0,
    val paused: Boolean = true,
    val glassesConnected: Boolean = false,
    val localAudioMuted: Boolean = true,
    val qualityMode: String = "600p", // "600p" | "high"
    val activeSourceMode: String = "webrtc", // "webrtc" | "youtube" | "screen"
    val screenMirroring: Boolean = false
)

object StreamingEngine {

    private const val PREFS_NAME = "hud_cinema_sender_prefs"
    private const val KEY_PIN = "sender_pin"

    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(StreamUiState())
    val state: StateFlow<StreamUiState> = _state.asStateFlow()

    private var appContext: Context? = null
    private var mediaServer: LocalMediaServer? = null
    private var webView: BackgroundWebView? = null
    private var engineReady: Boolean = false
    private var initialized: Boolean = false
    private var queuedYouTube: Triple<String, Int, String>? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun ensureInitialized(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        appContext = app

        val server = LocalMediaServer(app)
        val port = server.start()
        mediaServer = server

        val pin = getOrCreatePin(app)
        _state.update { it.copy(pin = pin) }

        mainHandler.post {
            if (webView != null) return@post
            val wv = BackgroundWebView(app).apply {
                keepAliveInBackground = true
                setBackgroundColor(android.graphics.Color.BLACK)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    cacheMode = WebSettings.LOAD_NO_CACHE
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                }
                addJavascriptInterface(JsBridge(), "CinemaBridge")
                webViewClient = WebViewClient()
                webChromeClient = object : WebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest?) {
                        request?.grant(request.resources)
                    }

                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
                }
                loadUrl("http://127.0.0.1:$port/sender_engine.html")
            }
            webView = wv
        }

        initialized = true
    }

    fun attachPreview(container: ViewGroup) {
        mainHandler.post {
            val wv = webView ?: return@post
            val parent = wv.parent as? ViewGroup
            if (parent === container) return@post
            parent?.removeView(wv)
            container.removeAllViews()
            container.addView(
                wv,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
    }

    fun detachPreview(container: ViewGroup) {
        mainHandler.post {
            val wv = webView ?: return@post
            if (wv.parent === container) {
                container.removeView(wv)
            }
        }
    }

    fun broadcastScreenFrame(jpegBytes: ByteArray) {
        mediaServer?.broadcastScreenFrame(jpegBytes)
    }

    fun broadcastAudioChunk(pcmBytes: ByteArray) {
        mediaServer?.broadcastAudioChunk(pcmBytes)
    }

    fun onScreenMirrorStarted() {
        val port = mediaServer?.port ?: return
        queuedYouTube = null
        _state.update {
            it.copy(
                screenMirroring = true,
                activeSourceMode = "screen",
                title = "Schermo Smartphone",
                paused = false,
                statusLevel = "ready",
                statusText = if (it.glassesConnected) {
                    "Trasmissione schermo attiva! Apri YouTube o qualsiasi app."
                } else {
                    "Mirroring pronto! Connetti gli occhiali con PIN ${it.pin} e apri YouTube."
                }
            )
        }
        evalJs("window.HudEngine && window.HudEngine.startScreenMirroring($port);")
    }

    fun onScreenMirrorStopped() {
        val wasMirroring = _state.value.screenMirroring
        if (!wasMirroring) return
        _state.update {
            it.copy(
                screenMirroring = false,
                activeSourceMode = if (it.activeSourceMode == "screen") "webrtc" else it.activeSourceMode,
                statusLevel = "ready",
                statusText = "Trasmissione schermo fermata."
            )
        }
        evalJs("window.HudEngine && window.HudEngine.stopScreenMirroring();")
    }

    fun onScreenMirrorError(message: String) {
        _state.update {
            it.copy(
                screenMirroring = false,
                statusLevel = "error",
                statusText = message
            )
        }
    }

    fun regeneratePin() {
        val app = appContext ?: return
        val nextPin = Random.nextInt(1000, 10000).toString()
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_PIN, nextPin).apply()
        _state.update { it.copy(pin = nextPin) }
        evalJs("window.HudEngine && window.HudEngine.initPeer(${JSONObject.quote(nextPin)});")
    }

    fun selectVideo(uri: Uri) {
        val app = appContext ?: return
        val server = mediaServer ?: return
        if (_state.value.screenMirroring) {
            CinemaStreamingService.stopScreenCapture(app)
        }
        val name = LocalMediaServer.queryDisplayName(app, uri)
        val title = name.substringBeforeLast('.')
        server.videoUri = uri
        server.videoFileName = name
        queuedYouTube = null

        _state.update { it.copy(videoName = name, title = title, activeSourceMode = "webrtc", screenMirroring = false) }
        val url = "http://127.0.0.1:${server.port}/video?v=${System.currentTimeMillis()}"
        evalJs("window.HudEngine && window.HudEngine.loadVideo(${JSONObject.quote(url)}, ${JSONObject.quote(title)});")
        CinemaStreamingService.startOrUpdate(app)
    }

    fun selectSubtitle(uri: Uri) {
        val app = appContext ?: return
        val server = mediaServer ?: return
        val name = LocalMediaServer.queryDisplayName(app, uri)
        server.subtitleUri = uri

        _state.update { it.copy(subtitleName = name, subtitleCount = 0) }
        val url = "http://127.0.0.1:${server.port}/subtitle?v=${System.currentTimeMillis()}"
        evalJs("window.HudEngine && window.HudEngine.loadSubtitleUrl(${JSONObject.quote(url)});")
    }

    fun sendYouTube(rawInput: String, optionalTitle: String = ""): Boolean {
        val info = extractYouTubeInfo(rawInput) ?: return false
        val app = appContext ?: return false
        if (_state.value.screenMirroring) {
            CinemaStreamingService.stopScreenCapture(app)
        }
        val label = optionalTitle.ifBlank { "YouTube • ${info.videoId}" }

        _state.update {
            it.copy(
                title = label,
                activeSourceMode = "youtube",
                screenMirroring = false,
                statusLevel = if (it.glassesConnected) "ready" else "connecting",
                statusText = if (it.glassesConnected) {
                    "YouTube inviato agli occhiali (${info.videoId})!"
                } else {
                    "YouTube pronto (${info.videoId}): connetti gli occhiali con PIN ${it.pin}"
                }
            )
        }

        if (engineReady) {
            evalJs(
                "window.HudEngine && window.HudEngine.sendYouTube(" +
                    "${JSONObject.quote(info.videoId)}, ${info.startSeconds}, ${JSONObject.quote(optionalTitle)});"
            )
        } else {
            queuedYouTube = Triple(info.videoId, info.startSeconds, optionalTitle)
        }
        CinemaStreamingService.startOrUpdate(app)
        return true
    }

    fun togglePlay() {
        evalJs("window.HudEngine && window.HudEngine.togglePlay();")
    }

    fun seekDelta(seconds: Int) {
        evalJs("window.HudEngine && window.HudEngine.seekDelta($seconds);")
    }

    fun seekToFraction(fraction: Double) {
        val clamped = fraction.coerceIn(0.0, 1.0)
        evalJs("window.HudEngine && window.HudEngine.seekToFraction($clamped);")
    }

    fun toggleLocalAudioMute() {
        val next = !_state.value.localAudioMuted
        _state.update { it.copy(localAudioMuted = next) }
        evalJs("window.HudEngine && window.HudEngine.setLocalAudioMuted($next);")
    }

    fun toggleQualityMode() {
        val next = if (_state.value.qualityMode == "600p") "high" else "600p"
        _state.update { it.copy(qualityMode = next) }
        evalJs("window.HudEngine && window.HudEngine.setQualityMode(${JSONObject.quote(next)});")
    }

    fun resendStream() {
        evalJs("window.HudEngine && window.HudEngine.resendStream();")
    }

    fun shutdown() {
        initialized = false
        engineReady = false
        queuedYouTube = null
        mainHandler.post {
            val wv = webView
            webView = null
            if (wv != null) {
                wv.keepAliveInBackground = false
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.destroy()
            }
        }
        mediaServer?.stop()
        mediaServer = null
        _state.value = StreamUiState()
    }

    private fun getOrCreatePin(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_PIN, null)
        if (!existing.isNullOrBlank() && existing.length == 4 && existing.all { it.isDigit() }) {
            return existing
        }
        val generated = Random.nextInt(1000, 10000).toString()
        prefs.edit().putString(KEY_PIN, generated).apply()
        return generated
    }

    private fun evalJs(script: String) {
        mainHandler.post {
            webView?.evaluateJavascript(script, null)
        }
    }

    private class JsBridge {
        @JavascriptInterface
        fun onEngineReady() {
            engineReady = true
            val st = _state.value
            evalJs("window.HudEngine.setLocalAudioMuted(${st.localAudioMuted});")
            evalJs("window.HudEngine.setQualityMode(${JSONObject.quote(st.qualityMode)});")
            evalJs("window.HudEngine.initPeer(${JSONObject.quote(st.pin)});")

            val queued = queuedYouTube
            if (queued != null) {
                queuedYouTube = null
                evalJs(
                    "window.HudEngine.sendYouTube(" +
                        "${JSONObject.quote(queued.first)}, ${queued.second}, ${JSONObject.quote(queued.third)});"
                )
            }
        }

        @JavascriptInterface
        fun onPinChanged(pin: String) {
            val app = appContext
            if (app != null && pin.length == 4 && pin.all { it.isDigit() }) {
                app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putString(KEY_PIN, pin).apply()
            }
            _state.update { it.copy(pin = pin) }
        }

        @JavascriptInterface
        fun onStatus(level: String, message: String) {
            _state.update { it.copy(statusLevel = level, statusText = message) }
            appContext?.let { CinemaStreamingService.refreshNotificationIfRunning(it) }
        }

        @JavascriptInterface
        fun onPlaybackState(
            title: String,
            currentTime: Double,
            duration: Double,
            paused: Boolean,
            glassesConnected: Boolean
        ) {
            _state.update {
                it.copy(
                    title = title.ifBlank { it.title },
                    currentTimeSec = currentTime,
                    durationSec = duration,
                    paused = paused,
                    glassesConnected = glassesConnected
                )
            }
            appContext?.let { CinemaStreamingService.refreshNotificationIfRunning(it) }
        }

        @JavascriptInterface
        fun onSubtitlesLoaded(count: Int) {
            _state.update { it.copy(subtitleCount = count) }
        }
    }

    fun extractYouTubeInfo(rawInput: String): YouTubeLinkInfo? {
        val text = rawInput.trim()
        if (text.isEmpty()) return null

        val idRegex = Regex("^[A-Za-z0-9_-]{11}$")
        if (idRegex.matches(text)) {
            return YouTubeLinkInfo(text, 0)
        }

        val urlRegex = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
        val candidate = urlRegex.find(text)?.value ?: text

        var videoId: String? = null
        var startSec = 0

        try {
            val uri = Uri.parse(if (candidate.startsWith("http", true)) candidate else "https://$candidate")
            val host = (uri.host ?: "").removePrefix("www.").lowercase()
            if (host == "youtu.be") {
                videoId = uri.pathSegments.firstOrNull()
            } else if (host.endsWith("youtube.com") || host.endsWith("youtube-nocookie.com")) {
                videoId = uri.getQueryParameter("v")
                if (videoId.isNullOrBlank()) {
                    val segs = uri.pathSegments
                    if (segs.size >= 2 && segs[0] in setOf("shorts", "live", "embed", "v")) {
                        videoId = segs[1]
                    }
                }
            }
            val tParam = uri.getQueryParameter("t") ?: uri.getQueryParameter("start")
            if (!tParam.isNullOrBlank()) {
                startSec = parseYouTubeTime(tParam)
            }
        } catch (_: Exception) {}

        if (videoId == null) {
            val fallback = Regex(
                "(?:youtu\\.be/|youtube\\.com/(?:watch\\?.*v=|shorts/|live/|embed/))([A-Za-z0-9_-]{11})",
                RegexOption.IGNORE_CASE
            ).find(text)
            videoId = fallback?.groupValues?.getOrNull(1)
        }

        return if (videoId != null && idRegex.matches(videoId)) {
            YouTubeLinkInfo(videoId, startSec)
        } else null
    }

    private fun parseYouTubeTime(raw: String): Int {
        raw.toIntOrNull()?.let { return it.coerceAtLeast(0) }
        var total = 0
        Regex("(\\d+)h", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { total += it * 3600 }
        Regex("(\\d+)m", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { total += it * 60 }
        Regex("(\\d+)s", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { total += it }
        return total
    }

    fun formatTime(seconds: Double): String {
        if (!seconds.isFinite() || seconds < 0) return "00:00"
        val total = seconds.toLong()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%02d:%02d", m, s)
    }
}
