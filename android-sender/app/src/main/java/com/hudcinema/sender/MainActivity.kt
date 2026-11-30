package com.hudcinema.sender

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hudcinema.sender.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var userSeeking = false

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional: foreground service still runs */ }

    private val videoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            StreamingEngine.selectVideo(uri)
        }
    }

    private val subtitlePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            StreamingEngine.selectSubtitle(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        requestNotificationsPermissionIfNeeded()

        StreamingEngine.ensureInitialized(applicationContext)
        CinemaStreamingService.startOrUpdate(applicationContext)
        StreamingEngine.attachPreview(binding.videoPreviewContainer)

        setupControls()
        observeEngineState()
    }

    override fun onResume() {
        super.onResume()
        StreamingEngine.attachPreview(binding.videoPreviewContainer)
    }

    override fun onDestroy() {
        StreamingEngine.detachPreview(binding.videoPreviewContainer)
        super.onDestroy()
    }

    private fun requestNotificationsPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun setupControls() {
        binding.btnNewPin.setOnClickListener {
            StreamingEngine.regeneratePin()
        }

        binding.btnPickVideo.setOnClickListener {
            videoPickerLauncher.launch(arrayOf("video/*", "*/*"))
        }

        binding.btnPickSub.setOnClickListener {
            subtitlePickerLauncher.launch(arrayOf("text/*", "application/x-subrip", "*/*"))
        }

        binding.btnToggleMute.setOnClickListener {
            StreamingEngine.toggleLocalAudioMute()
        }

        binding.btnToggleQuality.setOnClickListener {
            StreamingEngine.toggleQualityMode()
        }

        binding.btnPlayPause.setOnClickListener {
            StreamingEngine.togglePlay()
        }

        binding.btnSeekBack.setOnClickListener {
            StreamingEngine.seekDelta(-15)
        }

        binding.btnSeekFwd.setOnClickListener {
            StreamingEngine.seekDelta(15)
        }

        binding.btnResend.setOnClickListener {
            StreamingEngine.resendStream()
        }

        binding.btnOledBlackout.setOnClickListener {
            enterOledBlackout()
        }

        binding.oledOverlay.setOnClickListener {
            StreamingEngine.togglePlay()
        }

        binding.btnExitOled.setOnClickListener {
            exitOledBlackout()
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userSeeking = true
            }

            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = StreamingEngine.state.value.durationSec
                    if (dur > 0) {
                        binding.tvTimeCurrent.text = StreamingEngine.formatTime((progress / 1000.0) * dur)
                    }
                }
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userSeeking = false
                val progress = seekBar?.progress ?: 0
                StreamingEngine.seekToFraction(progress / 1000.0)
            }
        })
    }

    private fun observeEngineState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                StreamingEngine.state.collect { st ->
                    binding.tvPin.text = st.pin
                    binding.tvStatus.text = st.statusText
                    updateStatusDot(st.statusLevel)

                    if (st.videoName.isNotBlank()) {
                        binding.tvVideoName.text = st.videoName
                    }

                    if (st.subtitleName.isNotBlank()) {
                        binding.tvSubName.text = if (st.subtitleCount > 0) {
                            "${st.subtitleName} (${st.subtitleCount} righe)"
                        } else {
                            st.subtitleName
                        }
                    }

                    binding.btnPlayPause.text = if (st.paused) "Play" else "Pausa"

                    binding.btnToggleMute.text = if (st.localAudioMuted) {
                        "Solo Occhiali: ON"
                    } else {
                        "Solo Occhiali: OFF"
                    }
                    val muteColor = ContextCompat.getColor(
                        this@MainActivity,
                        if (st.localAudioMuted) R.color.primary else R.color.text_muted
                    )
                    binding.btnToggleMute.setTextColor(muteColor)

                    binding.btnToggleQuality.text = if (st.qualityMode == "600p") {
                        "Qualità: 600p"
                    } else {
                        "Qualità: HD"
                    }

                    val curStr = StreamingEngine.formatTime(st.currentTimeSec)
                    val durStr = StreamingEngine.formatTime(st.durationSec)
                    if (!userSeeking) {
                        binding.tvTimeCurrent.text = curStr
                        binding.tvTimeDuration.text = durStr
                        val progress = if (st.durationSec > 0) {
                            ((st.currentTimeSec / st.durationSec) * 1000.0).toInt().coerceIn(0, 1000)
                        } else 0
                        binding.seekBar.progress = progress
                    }

                    binding.tvOledTime.text = "$curStr / $durStr  •  Tocca per Play/Pausa"
                }
            }
        }
    }

    private fun updateStatusDot(level: String) {
        val colorRes = when (level) {
            "ready" -> R.color.primary
            "error" -> R.color.danger
            else -> R.color.warn
        }
        val dot = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(this@MainActivity, colorRes))
        }
        binding.statusDot.background = dot
    }

    private fun enterOledBlackout() {
        binding.oledOverlay.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val attrs = window.attributes
        attrs.screenBrightness = 0.01f
        window.attributes = attrs
    }

    private fun exitOledBlackout() {
        binding.oledOverlay.visibility = View.GONE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val attrs = window.attributes
        attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = attrs
    }
}
