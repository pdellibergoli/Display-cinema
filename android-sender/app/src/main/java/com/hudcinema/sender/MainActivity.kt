package com.hudcinema.sender

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hudcinema.sender.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var userSeeking = false
    private var availableUpdate: UpdateInfo? = null
    private var pendingInstallApk: File? = null
    private var isDownloadingUpdate = false

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional: foreground service still runs */ }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Proceed with MediaProjection consent regardless (video works even if audio denied)
        launchScreenCaptureConsent()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            CinemaStreamingService.startScreenCapture(applicationContext, result.resultCode, data)
            Toast.makeText(
                this,
                "Trasmissione schermo avviata! Ora apri YouTube sul telefono.",
                Toast.LENGTH_LONG
            ).show()
        } else {
            Toast.makeText(this, "Trasmissione schermo annullata.", Toast.LENGTH_SHORT).show()
        }
    }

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

        binding.tvVersionSubtitle.text =
            "v${BuildConfig.VERSION_NAME} (build #${BuildConfig.VERSION_CODE}) • Meta Ray-Ban Display"

        requestNotificationsPermissionIfNeeded()

        StreamingEngine.ensureInitialized(applicationContext)
        CinemaStreamingService.startOrUpdate(applicationContext)
        StreamingEngine.attachPreview(binding.videoPreviewContainer)

        setupControls()
        observeEngineState()

        handleIncomingShareIntent(intent)
        checkForGitHubUpdate(silent = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        StreamingEngine.attachPreview(binding.videoPreviewContainer)

        // If the user just granted "Install unknown apps" permission, resume APK install automatically
        val pending = pendingInstallApk
        if (pending != null && pending.exists() && AppUpdater.canInstallPackages(this)) {
            pendingInstallApk = null
            AppUpdater.launchApkInstaller(this, pending)
        }
    }

    override fun onDestroy() {
        StreamingEngine.detachPreview(binding.videoPreviewContainer)
        super.onDestroy()
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim() ?: return
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim() ?: ""

        binding.etYoutubeUrl.setText(sharedText)
        val ok = StreamingEngine.sendYouTube(sharedText, subject)
        if (ok) {
            Toast.makeText(this, "YouTube pronto per i Ray-Ban Display!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Link condiviso non riconosciuto come video YouTube.", Toast.LENGTH_LONG).show()
        }
        // Prevent re-handling on activity recreation
        intent.action = null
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

    private fun toggleScreenMirroring() {
        if (StreamingEngine.state.value.screenMirroring) {
            CinemaStreamingService.stopScreenCapture(applicationContext)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }
        }
        launchScreenCaptureConsent()
    }

    private fun launchScreenCaptureConsent() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun setupControls() {
        binding.btnCheckUpdate.setOnClickListener {
            checkForGitHubUpdate(silent = false)
        }

        binding.btnDismissUpdate.setOnClickListener {
            binding.updateBanner.visibility = View.GONE
        }

        binding.btnInstallUpdate.setOnClickListener {
            val update = availableUpdate ?: return@setOnClickListener
            if (!isDownloadingUpdate) {
                downloadAndInstallUpdate(update)
            }
        }

        binding.btnNewPin.setOnClickListener {
            StreamingEngine.regeneratePin()
        }

        binding.btnScreenMirror.setOnClickListener {
            toggleScreenMirroring()
        }

        binding.btnSendYoutube.setOnClickListener {
            submitYouTubeInput()
        }

        binding.etYoutubeUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                submitYouTubeInput()
                true
            } else false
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

    private fun submitYouTubeInput() {
        val raw = binding.etYoutubeUrl.text?.toString().orEmpty()
        if (!StreamingEngine.sendYouTube(raw)) {
            Toast.makeText(this, "Incolla un link YouTube valido (youtube.com o youtu.be)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkForGitHubUpdate(silent: Boolean) {
        if (!silent) {
            binding.btnCheckUpdate.isEnabled = false
            binding.btnCheckUpdate.text = "..."
        }
        lifecycleScope.launch {
            val info = AppUpdater.checkForUpdate()
            binding.btnCheckUpdate.isEnabled = true
            binding.btnCheckUpdate.text = "Aggiorna"

            if (info != null) {
                availableUpdate = info
                val commitTag = if (info.commit.isNotBlank()) " • ${info.commit}" else ""
                binding.tvUpdateTitle.text =
                    "Nuova versione disponibile: v${info.versionName} (build #${info.versionCode}$commitTag)"
                binding.tvUpdateNotes.text = info.notes
                binding.btnInstallUpdate.isEnabled = true
                binding.btnInstallUpdate.text = "Scarica e Aggiorna"
                binding.updateBanner.visibility = View.VISIBLE
            } else if (!silent) {
                Toast.makeText(
                    this@MainActivity,
                    "Hai già l'ultima versione (v${BuildConfig.VERSION_NAME} #${BuildConfig.VERSION_CODE})",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun downloadAndInstallUpdate(update: UpdateInfo) {
        isDownloadingUpdate = true
        binding.btnInstallUpdate.isEnabled = false
        binding.btnInstallUpdate.text = "Download 0%..."

        lifecycleScope.launch {
            try {
                val apkFile = AppUpdater.downloadApk(this@MainActivity, update.apkUrl) { pct ->
                    runOnUiThread {
                        binding.btnInstallUpdate.text = "Download $pct%..."
                    }
                }
                isDownloadingUpdate = false
                binding.btnInstallUpdate.isEnabled = true
                binding.btnInstallUpdate.text = "Installa APK"

                if (AppUpdater.canInstallPackages(this@MainActivity)) {
                    AppUpdater.launchApkInstaller(this@MainActivity, apkFile)
                } else {
                    pendingInstallApk = apkFile
                    Toast.makeText(
                        this@MainActivity,
                        "Abilita 'Consenti da questa origine' per completare l'aggiornamento.",
                        Toast.LENGTH_LONG
                    ).show()
                    AppUpdater.openInstallPermissionSettings(this@MainActivity)
                }
            } catch (e: Exception) {
                isDownloadingUpdate = false
                binding.btnInstallUpdate.isEnabled = true
                binding.btnInstallUpdate.text = "Riprova download"
                Toast.makeText(
                    this@MainActivity,
                    "Errore download aggiornamento: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun observeEngineState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                StreamingEngine.state.collect { st ->
                    binding.tvPin.text = st.pin
                    binding.tvStatus.text = st.statusText
                    updateStatusDot(st.statusLevel)

                    if (st.screenMirroring) {
                        binding.btnScreenMirror.text = "⏹ Ferma Trasmissione Schermo"
                        binding.btnScreenMirror.backgroundTintList =
                            ContextCompat.getColorStateList(this@MainActivity, R.color.danger)
                        binding.btnScreenMirror.setTextColor(
                            ContextCompat.getColor(this@MainActivity, R.color.text_primary)
                        )
                    } else {
                        binding.btnScreenMirror.text = "▶ Avvia Trasmissione Schermo + Audio"
                        binding.btnScreenMirror.backgroundTintList =
                            ContextCompat.getColorStateList(this@MainActivity, R.color.accent)
                        binding.btnScreenMirror.setTextColor(
                            ContextCompat.getColor(this@MainActivity, R.color.bg_black)
                        )
                    }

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

                    val prefix = if (st.activeSourceMode == "youtube") "YouTube • " else ""
                    binding.tvOledTime.text = "$prefix$curStr / $durStr  •  Tocca per Play/Pausa"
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
