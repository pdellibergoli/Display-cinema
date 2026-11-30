package com.hudcinema.sender

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures the Android screen via MediaProjection (scaled to max 600px, ~16 fps, low-CPU JPEG)
 * and internal app audio via AudioPlaybackCapture (Android 10+, batched 80ms PCM chunks).
 * Non-blocking design ensures ImageReader never stalls even when switching apps or rotating.
 */
class ScreenCaptureManager(
    private val context: Context,
    private val onFrameEncoded: (ByteArray) -> Unit,
    private val onAudioChunk: (ByteArray) -> Unit,
    private val onStopped: () -> Unit
) {
    private val running = AtomicBoolean(false)
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null

    private var currentWidth = 0
    private var currentHeight = 0
    private var lastFrameMs = 0L
    private var lastOrientationCheckMs = 0L
    private var reusableBitmap: Bitmap? = null
    private val jpegOut = ByteArrayOutputStream(32 * 1024)

    fun start(projection: MediaProjection) {
        stop()
        running.set(true)
        mediaProjection = projection

        val thread = HandlerThread("HudScreenCapture").also { it.start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        captureHandler = handler

        // Required on Android 14+ BEFORE createVirtualDisplay()
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (running.get()) {
                    stop()
                    Handler(Looper.getMainLooper()).post { onStopped() }
                }
            }
        }, handler)

        setupVirtualDisplay(projection, handler)
        startInternalAudioCapture(projection)
    }

    private fun computeScaledMetrics(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val rawW: Int
        val rawH: Int
        val dpi: Int

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            rawW = bounds.width().coerceAtLeast(320)
            rawH = bounds.height().coerceAtLeast(320)
            dpi = context.resources.displayMetrics.densityDpi
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            rawW = dm.widthPixels.coerceAtLeast(320)
            rawH = dm.heightPixels.coerceAtLeast(320)
            dpi = dm.densityDpi
        }

        val maxEdge = 600.0
        val scale = minOf(maxEdge / rawW.toDouble(), maxEdge / rawH.toDouble(), 1.0)
        val w = ((rawW * scale).toInt() and 0xFFFE).coerceAtLeast(160)
        val h = ((rawH * scale).toInt() and 0xFFFE).coerceAtLeast(160)
        return Triple(w, h, dpi.coerceAtLeast(120))
    }

    private fun setupVirtualDisplay(projection: MediaProjection, handler: Handler) {
        val (w, h, dpi) = computeScaledMetrics()
        currentWidth = w
        currentHeight = h

        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        reusableBitmap?.recycle()
        reusableBitmap = null

        // 4 buffers prevent starvation when Android swaps surfaces during app switching
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4)
        imageReader = reader

        reader.setOnImageAvailableListener({ r ->
            if (!running.get()) return@setOnImageAvailableListener
            val image = try { r.acquireLatestImage() } catch (_: Exception) { null }
                ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                // Target ~16-18 fps (56ms interval): smooth on 600px HUD, low CPU/bandwidth
                if (now - lastFrameMs < 56L) {
                    return@setOnImageAvailableListener
                }
                lastFrameMs = now

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * image.width
                val bitmapWidth = image.width + rowPadding / pixelStride

                var bmp = reusableBitmap
                if (bmp == null || bmp.width != bitmapWidth || bmp.height != image.height) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(bitmapWidth, image.height, Bitmap.Config.ARGB_8888)
                    reusableBitmap = bmp
                }
                bmp.copyPixelsFromBuffer(buffer)

                val outBmp = if (bitmapWidth > image.width) {
                    Bitmap.createBitmap(bmp, 0, 0, image.width, image.height)
                } else {
                    bmp
                }

                jpegOut.reset()
                outBmp.compress(Bitmap.CompressFormat.JPEG, 68, jpegOut)
                if (outBmp !== bmp) {
                    outBmp.recycle()
                }
                // Non-blocking enqueue into LocalMediaServer latest-frame slot
                onFrameEncoded(jpegOut.toByteArray())

                if (now - lastOrientationCheckMs > 1000L) {
                    lastOrientationCheckMs = now
                    val (nw, nh, _) = computeScaledMetrics()
                    if (nw != currentWidth || nh != currentHeight) {
                        handler.post {
                            if (running.get()) {
                                mediaProjection?.let { setupVirtualDisplay(it, handler) }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Ignore transient frame errors during rotation/app switch
            } finally {
                try { image.close() } catch (_: Exception) {}
            }
        }, handler)

        virtualDisplay = projection.createVirtualDisplay(
            "HudCinemaScreenMirror",
            w,
            h,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    @SuppressLint("MissingPermission")
    private fun startInternalAudioCapture(projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return

        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val sampleRate = 48_000
            val channelMask = AudioFormat.CHANNEL_IN_MONO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            // 80ms of 48kHz 16-bit mono PCM = 3840 samples = 7680 bytes (12.5 chunks/sec -> minimal WebView GC)
            val chunkBytes = 7680
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, encoding).coerceAtLeast(chunkBytes * 2)

            val record = AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return
            }

            audioRecord = record
            record.startRecording()

            val t = Thread({
                val chunk = ByteArray(chunkBytes)
                while (running.get()) {
                    var offset = 0
                    while (offset < chunk.size && running.get()) {
                        val read = try {
                            record.read(chunk, offset, chunk.size - offset)
                        } catch (_: Exception) {
                            -1
                        }
                        if (read <= 0) {
                            offset = -1
                            break
                        }
                        offset += read
                    }
                    if (offset > 0) {
                        onAudioChunk(chunk.copyOf(offset))
                    } else if (offset < 0) {
                        break
                    }
                }
            }, "HudAudioCapture").also { it.start() }
            audioThread = t
        } catch (_: Exception) {
            // Audio capture is best-effort; video mirroring continues cleanly if unavailable
        }
    }

    fun stop() {
        running.set(false)

        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        audioThread?.interrupt()
        audioThread = null

        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null

        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null

        reusableBitmap?.recycle()
        reusableBitmap = null

        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null

        try { captureThread?.quitSafely() } catch (_: Exception) {}
        captureThread = null
        captureHandler = null
    }
}
