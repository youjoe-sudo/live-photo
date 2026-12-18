package com.hamoudi.livephoto

import android.Manifest
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.hamoudi.livephoto.databinding.ActivityMainBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var controller: CaptureController? = null
    private var latestState: CaptureController.UiState? = null
    private var pulseAnimator: ValueAnimator? = null
    private var successHideJob: Job? = null
    private var permissionDenied = false
    private var audioDeniedNotified = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val cameraGranted = result[Manifest.permission.CAMERA] == true || hasCameraPermission()
        val audioGranted = result[Manifest.permission.RECORD_AUDIO] == true || hasAudioPermission()
        if (!cameraGranted) {
            permissionDenied = true
            showPermissionOverlay(denied = true)
            return@registerForActivityResult
        }
        permissionDenied = false
        binding.permissionOverlay.isVisible = false
        if (!audioGranted && !audioDeniedNotified) {
            audioDeniedNotified = true
            Toast.makeText(this, R.string.audio_denied_toast, Toast.LENGTH_SHORT).show()
        }
        startController()
    }

    private val pickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val name = result.data?.getStringExtra(CoverPickerActivity.EXTRA_DISPLAY_NAME)
            showSuccess(name)
        }
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            hasCameraPermission() &&
            controller?.isRunning != true
        ) {
            startController()
        }
    }

    private val controllerListener = object : CaptureController.Listener {
        override fun onStateChanged(state: CaptureController.UiState) {
            render(state)
        }

        override fun onCaptureReady(result: CaptureController.CaptureResult) {
            launchCoverPicker(result)
        }

        override fun onError(message: String) {
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val insetsController = WindowInsetsControllerCompat(window, binding.root)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false

        applyInsets()

        controller = CaptureController(
            context = applicationContext,
            lifecycleOwner = this,
            previewView = binding.previewView,
            listener = controllerListener
        )

        binding.shutter.setOnClickListener { onShutterClick() }
        binding.shutter.isEnabled = false
        binding.permissionGrantButton.setOnClickListener { requestPermissions() }
        binding.permissionSettingsButton.setOnClickListener { openAppSettings() }

        binding.previewView.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                view.performClick()
                controller?.focusAt(event.x, event.y)
                showFocusRing(event.x, event.y)
            }
            true
        }

        if (!hasCameraPermission()) {
            showPermissionOverlay(denied = false)
            val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_ASKED_CAMERA, false)) {
                prefs.edit().putBoolean(KEY_ASKED_CAMERA, true).apply()
                binding.root.post { requestPermissions() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasCameraPermission()) {
            binding.permissionOverlay.isVisible = false
            startController()
        } else if (!binding.permissionOverlay.isVisible) {
            showPermissionOverlay(denied = permissionDenied)
        }
    }

    override fun onPause() {
        super.onPause()
        controller?.stop()
        stopPulse()
        binding.shutter.isEnabled = false
        successHideJob?.cancel()
        binding.successBanner.isVisible = false
        binding.focusRing.animate().cancel()
        binding.focusRing.isVisible = false
    }

    override fun onDestroy() {
        controller?.stop()
        controller = null
        super.onDestroy()
    }

    private fun startController() {
        val c = controller ?: return
        if (c.isRunning) return
        c.audioEnabled = hasAudioPermission()
        c.start()
    }

    private fun onShutterClick() {
        val c = controller ?: return
        val state = latestState
        if (state?.phase != CaptureController.Phase.READY || !binding.shutter.isEnabled) return
        binding.shutter.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        c.capture()
    }

    private fun render(state: CaptureController.UiState) {
        latestState = state
        binding.shutter.setProgress(state.progress)
        binding.shutter.setCapturing(state.phase == CaptureController.Phase.CAPTURING)
        binding.shutter.isEnabled = state.phase == CaptureController.Phase.READY

        binding.statusText.setText(
            when (state.phase) {
                CaptureController.Phase.PREPARING -> R.string.status_preparing
                CaptureController.Phase.READY -> R.string.status_ready
                CaptureController.Phase.CAPTURING -> R.string.status_capturing
                CaptureController.Phase.PROCESSING -> R.string.status_processing
                CaptureController.Phase.IDLE -> R.string.status_idle
            }
        )

        val notes = ArrayList<String>(2)
        if (!state.fullRes) notes.add(getString(R.string.note_fallback))
        if (!state.audio) notes.add(getString(R.string.note_no_audio))
        binding.qualityNote.isVisible = notes.isNotEmpty() &&
            (state.phase == CaptureController.Phase.READY ||
                state.phase == CaptureController.Phase.PREPARING)
        if (notes.isNotEmpty()) {
            binding.qualityNote.text = notes.joinToString(getString(R.string.note_separator))
        }

        binding.recordingPill.isVisible = state.phase == CaptureController.Phase.CAPTURING
        if (state.phase == CaptureController.Phase.CAPTURING) {
            startPulse()
            hideSuccessBanner(immediate = true)
        } else {
            stopPulse()
        }
    }

    private fun startPulse() {
        if (pulseAnimator?.isStarted == true) return
        pulseAnimator = ValueAnimator.ofFloat(1f, 0.25f).apply {
            duration = 520
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { binding.recordingDot.alpha = it.animatedValue as Float }
            start()
        }
    }

    private fun stopPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        binding.recordingDot.alpha = 1f
    }

    private fun launchCoverPicker(result: CaptureController.CaptureResult) {
        val intent = Intent(this, CoverPickerActivity::class.java).apply {
            putExtra(CoverPickerActivity.EXTRA_VIDEO_PATH, result.videoPath)
            putExtra(CoverPickerActivity.EXTRA_STILL_PATH, result.stillPath)
            putExtra(CoverPickerActivity.EXTRA_PRESS_US, result.pressUs)
            putExtra(CoverPickerActivity.EXTRA_DURATION_US, result.durationUs)
            putExtra(CoverPickerActivity.EXTRA_BASE_NAME, result.baseName)
            putExtra(CoverPickerActivity.EXTRA_FULL_RES, result.fullRes)
            putExtra(CoverPickerActivity.EXTRA_AUDIO, result.audio)
        }
        try {
            pickerLauncher.launch(intent)
        } catch (_: Throwable) {
            Toast.makeText(this, R.string.capture_error_generic, Toast.LENGTH_SHORT).show()
            controller?.resumeAfterCapture()
        }
    }

    private fun showSuccess(displayName: String?) {
        successHideJob?.cancel()
        binding.successBanner.isVisible = true
        binding.successBanner.alpha = 0f
        binding.successBanner.translationY = -dp(18).toFloat()
        binding.successBanner.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(220)
            .start()
        successHideJob = lifecycleScope.launch {
            delay(4_500)
            hideSuccessBanner()
        }
        if (!displayName.isNullOrBlank()) {
            binding.successBanner.contentDescription = displayName
        }
    }

    private fun hideSuccessBanner(immediate: Boolean = false) {
        successHideJob?.cancel()
        successHideJob = null
        if (!binding.successBanner.isVisible) return
        if (immediate) {
            binding.successBanner.animate().cancel()
            binding.successBanner.isVisible = false
            binding.successBanner.alpha = 1f
            binding.successBanner.translationY = 0f
            return
        }
        binding.successBanner.animate()
            .alpha(0f)
            .translationY(-dp(14).toFloat())
            .setDuration(180)
            .withEndAction {
                binding.successBanner.isVisible = false
                binding.successBanner.alpha = 1f
                binding.successBanner.translationY = 0f
            }
            .start()
    }

    private fun showFocusRing(x: Float, y: Float) {
        val ring = binding.focusRing
        val size = if (ring.width > 0) ring.width.toFloat() else dp(64).toFloat()
        ring.animate().cancel()
        ring.translationX = x - size / 2f
        ring.translationY = y - size / 2f
        ring.isVisible = true
        ring.scaleX = 1.35f
        ring.scaleY = 1.35f
        ring.alpha = 1f
        ring.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(0f)
            .setStartDelay(420)
            .setDuration(420)
            .withEndAction { ring.isVisible = false }
            .start()
    }

    private fun requestPermissions() {
        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO
            )
        )
    }

    private fun showPermissionOverlay(denied: Boolean) {
        binding.permissionOverlay.isVisible = true
        binding.permissionBody.setText(
            if (denied) R.string.permission_camera_denied else R.string.permission_body
        )
        val permanentlyDenied = denied &&
            !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        binding.permissionGrantButton.isVisible = !permanentlyDenied
        binding.permissionSettingsButton.isVisible = permanentlyDenied
    }

    private fun openAppSettings() {
        try {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null)
            )
            startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(this, R.string.permission_camera_required, Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            binding.topBar.updatePadding(top = dp(14) + bars.top)
            binding.bottomControls.updatePadding(bottom = dp(22) + bars.bottom)
            val pillLp = binding.recordingPill.layoutParams as FrameLayout.LayoutParams
            pillLp.topMargin = bars.top + dp(86)
            binding.recordingPill.layoutParams = pillLp
            val bannerLp = binding.successBanner.layoutParams as FrameLayout.LayoutParams
            bannerLp.topMargin = bars.top + dp(86)
            binding.successBanner.layoutParams = bannerLp
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val PREFS = "live_photo_prefs"
        private const val KEY_ASKED_CAMERA = "asked_camera"
    }
}
