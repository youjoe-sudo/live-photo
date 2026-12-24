package com.hamoudi.livephoto

import android.Manifest
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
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
    private var sliderHideJob: Job? = null
    private var permissionDenied = false
    private var audioDeniedNotified = false
    private var selectedDurationSeconds = CaptureController.DEFAULT_DURATION_SECONDS
    private var canSwitchCamera = false
    private var focusRequestId = 0
    private var flashMode = CaptureController.FlashMode.OFF
    private var wideAspect = false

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

        override fun onCameraInfoChanged(info: CaptureController.CameraUiInfo) {
            canSwitchCamera = info.hasFront && info.hasBack
            hideFocusUi()
            updateSwitchButton(latestState?.phase)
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

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        selectedDurationSeconds = prefs.getInt(
            KEY_DURATION,
            CaptureController.DEFAULT_DURATION_SECONDS
        ).coerceIn(
            CaptureController.MIN_DURATION_SECONDS,
            CaptureController.MAX_DURATION_SECONDS
        )

        val captureController = CaptureController(
            context = applicationContext,
            lifecycleOwner = this,
            previewView = binding.previewView,
            listener = controllerListener
        )
        flashMode = when (prefs.getString(KEY_FLASH, null)) {
            "on" -> CaptureController.FlashMode.ON
            "torch" -> CaptureController.FlashMode.TORCH
            else -> CaptureController.FlashMode.OFF
        }
        wideAspect = prefs.getBoolean(KEY_ASPECT, false)
        captureController.durationSeconds = selectedDurationSeconds
        captureController.flashMode = flashMode
        captureController.wideAspect = wideAspect
        controller = captureController

        buildDurationOptions()
        updateDurationUi()

        binding.flashButton.setOnClickListener { cycleFlash() }
        binding.aspectChip.setOnClickListener { toggleAspect() }
        updateCaptureOptionsUi()

        binding.shutter.setOnClickListener { onShutterClick() }
        binding.shutter.isEnabled = false
        binding.permissionGrantButton.setOnClickListener { requestPermissions() }
        binding.permissionSettingsButton.setOnClickListener { openAppSettings() }

        binding.switchCamera.setOnClickListener { onSwitchCameraClick() }
        binding.switchCamera.isEnabled = false
        binding.switchCamera.alpha = 0.35f

        binding.exposureSlider.onExposureChanged = { index ->
            controller?.setExposureIndex(index)
        }
        binding.exposureSlider.onInteraction = {
            scheduleSliderHide()
        }

        binding.previewView.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                view.performClick()
                handlePreviewTap(event.x, event.y)
            }
            true
        }

        if (!hasCameraPermission()) {
            showPermissionOverlay(denied = false)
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
        hideFocusUi()
        binding.shutter.isEnabled = false
        successHideJob?.cancel()
        binding.successBanner.isVisible = false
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
        c.durationSeconds = selectedDurationSeconds
        c.start()
    }

    private fun onShutterClick() {
        val c = controller ?: return
        val state = latestState
        if (state?.phase != CaptureController.Phase.READY || !binding.shutter.isEnabled) return
        binding.shutter.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        hideFocusUi()
        c.capture()
    }

    private fun onSwitchCameraClick() {
        val c = controller ?: return
        if (!canSwitchCamera) {
            Toast.makeText(this, R.string.camera_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        binding.switchCamera.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        hideFocusUi()
        binding.switchCameraIcon.animate().rotationBy(180f).setDuration(260).start()
        c.switchCamera()
    }

    private fun handlePreviewTap(x: Float, y: Float) {
        val c = controller ?: return
        if (!c.isRunning) return
        val token = ++focusRequestId
        cancelSliderHide()
        hideExposureSlider(immediate = true)
        binding.focusRing.showAt(x, y)
        c.focusAt(
            x,
            y,
            onStarted = { info ->
                if (token == focusRequestId) {
                    if (info.exposureSupported) {
                        binding.exposureSlider.configure(
                            info.exposureMin,
                            info.exposureMax,
                            info.exposureStepEv,
                            info.exposureIndex
                        )
                        positionAndShowSlider(x, y)
                        scheduleSliderHide()
                    } else {
                        hideExposureSlider(immediate = true)
                    }
                }
            },
            onComplete = { success ->
                if (token == focusRequestId) {
                    binding.focusRing.resolve(success)
                }
            }
        )
    }

    private fun positionAndShowSlider(focusX: Float, focusY: Float) {
        val slider = binding.exposureSlider
        val rootW = binding.root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val rootH = binding.root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val sliderW = slider.width.takeIf { it > 0 } ?: dp(56)
        val sliderH = slider.height.takeIf { it > 0 } ?: dp(208)
        val margin = dp(10).toFloat()
        val gap = dp(46).toFloat()
        var sx = focusX + gap
        if (sx + sliderW > rootW - margin) sx = focusX - gap - sliderW
        sx = sx.coerceIn(margin, (rootW - sliderW - margin).coerceAtLeast(margin))
        val minY = dp(96)
        val maxY = (rootH - sliderH - dp(120)).coerceAtLeast(minY)
        val sy = (focusY - sliderH / 2f).coerceIn(minY.toFloat(), maxY.toFloat())
        slider.animate().cancel()
        slider.translationX = sx.toFloat()
        slider.translationY = sy
        if (!slider.isVisible) {
            slider.alpha = 0f
            slider.isVisible = true
        }
        slider.animate().alpha(1f).setDuration(150).start()
    }

    private fun scheduleSliderHide() {
        sliderHideJob?.cancel()
        sliderHideJob = lifecycleScope.launch {
            delay(SLIDER_HIDE_DELAY_MS)
            hideExposureSlider(immediate = false)
        }
    }

    private fun cancelSliderHide() {
        sliderHideJob?.cancel()
        sliderHideJob = null
    }

    private fun hideExposureSlider(immediate: Boolean) {
        val slider = binding.exposureSlider
        if (!slider.isVisible) return
        slider.animate().cancel()
        if (immediate) {
            slider.isVisible = false
            slider.alpha = 1f
            return
        }
        slider.animate()
            .alpha(0f)
            .setDuration(180)
            .withEndAction {
                slider.isVisible = false
                slider.alpha = 1f
            }
            .start()
    }

    private fun hideFocusUi() {
        focusRequestId++
        cancelSliderHide()
        binding.focusRing.cancel()
        binding.exposureSlider.animate().cancel()
        binding.exposureSlider.isVisible = false
        binding.exposureSlider.alpha = 1f
    }

    private fun buildDurationOptions() {
        val container = binding.durationOptions
        container.removeAllViews()
        val typeface = ResourcesCompat.getFont(this, R.font.ibm_plex_sans_arabic)
        for (seconds in CaptureController.MIN_DURATION_SECONDS..CaptureController.MAX_DURATION_SECONDS) {
            val chip = TextView(this)
            chip.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34)
            ).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
            chip.gravity = Gravity.CENTER
            chip.setPadding(dp(12), 0, dp(12), 0)
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            chip.typeface = typeface
            chip.background = ContextCompat.getDrawable(this, R.drawable.bg_duration_chip)
            chip.text = getString(R.string.duration_chip, toArabicDigits(seconds))
            chip.contentDescription = getString(R.string.duration_chip_cd, toArabicDigits(seconds))
            chip.tag = seconds
            chip.isClickable = true
            chip.isFocusable = true
            chip.setOnClickListener { selectDuration(seconds) }
            container.addView(chip)
        }
    }

    private fun selectDuration(seconds: Int) {
        val clamped = seconds.coerceIn(
            CaptureController.MIN_DURATION_SECONDS,
            CaptureController.MAX_DURATION_SECONDS
        )
        if (clamped == selectedDurationSeconds) return
        selectedDurationSeconds = clamped
        controller?.durationSeconds = clamped
        getSharedPreferences(PREFS, MODE_PRIVATE)
            .edit()
            .putInt(KEY_DURATION, clamped)
            .apply()
        updateDurationUi()
    }

    private fun updateDurationUi() {
        val container = binding.durationOptions
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i) as? TextView ?: continue
            val seconds = child.tag as? Int ?: continue
            val selected = seconds == selectedDurationSeconds
            child.isSelected = selected
            child.setTextColor(
                ContextCompat.getColor(this, if (selected) R.color.ink else R.color.cream)
            )
        }
        binding.durationPillText.text = getString(
            R.string.duration_pill_value,
            toArabicDigits(selectedDurationSeconds)
        )
        val half = if (selectedDurationSeconds % 2 == 0) {
            toArabicDigits(selectedDurationSeconds / 2)
        } else {
            toArabicDigits(selectedDurationSeconds / 2) + "٫٥"
        }
        binding.hintText.text = getString(R.string.hint_capture_duration, half, half)
    }

    private fun toArabicDigits(value: Int): String {
        val builder = StringBuilder()
        for (ch in value.toString()) {
            if (ch in '0'..'9') {
                builder.append(('٠'.code + (ch - '0')).toChar())
            } else {
                builder.append(ch)
            }
        }
        return builder.toString()
    }

    private fun updateSwitchButton(phase: CaptureController.Phase?) {
        val canSwitchNow = canSwitchCamera &&
            (phase == CaptureController.Phase.READY ||
                phase == CaptureController.Phase.PREPARING)
        binding.switchCamera.isEnabled = canSwitchNow
        binding.switchCamera.alpha = when {
            !canSwitchCamera -> 0.35f
            canSwitchNow -> 1f
            else -> 0.5f
        }
    }

    private fun render(state: CaptureController.UiState) {
        latestState = state
        binding.shutter.setProgress(state.progress)
        binding.shutter.setCapturing(state.phase == CaptureController.Phase.CAPTURING)
        binding.shutter.isEnabled = state.phase == CaptureController.Phase.READY
        updateSwitchButton(state.phase)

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

    private fun cycleFlash() {
        flashMode = when (flashMode) {
            CaptureController.FlashMode.OFF -> CaptureController.FlashMode.ON
            CaptureController.FlashMode.ON -> CaptureController.FlashMode.TORCH
            CaptureController.FlashMode.TORCH -> CaptureController.FlashMode.OFF
        }
        controller?.updateFlashMode(flashMode)
        saveCaptureOptions()
        updateCaptureOptionsUi()
    }

    private fun toggleAspect() {
        wideAspect = !wideAspect
        controller?.setAspect(wideAspect)
        saveCaptureOptions()
        updateCaptureOptionsUi()
    }

    private fun saveCaptureOptions() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_ASPECT, wideAspect)
            .putString(
                KEY_FLASH,
                when (flashMode) {
                    CaptureController.FlashMode.ON -> "on"
                    CaptureController.FlashMode.TORCH -> "torch"
                    CaptureController.FlashMode.OFF -> "off"
                }
            )
            .apply()
    }

    private fun updateCaptureOptionsUi() {
        binding.flashButton.setImageResource(
            when (flashMode) {
                CaptureController.FlashMode.OFF -> R.drawable.ic_flash_off
                CaptureController.FlashMode.ON -> R.drawable.ic_flash_on
                CaptureController.FlashMode.TORCH -> R.drawable.ic_flash_torch
            }
        )
        binding.flashButton.alpha = if (flashMode == CaptureController.FlashMode.OFF) 0.55f else 1f
        binding.flashButton.contentDescription = getString(
            when (flashMode) {
                CaptureController.FlashMode.OFF -> R.string.flash_off
                CaptureController.FlashMode.ON -> R.string.flash_on
                CaptureController.FlashMode.TORCH -> R.string.flash_torch
            }
        )
        binding.aspectChip.text = getString(if (wideAspect) R.string.aspect_169 else R.string.aspect_43)
    }

    companion object {
        private const val PREFS = "live_photo_prefs"
        private const val KEY_ASKED_CAMERA = "asked_camera"
        private const val KEY_DURATION = "duration_seconds"
        private const val KEY_FLASH = "flash_mode"
        private const val KEY_ASPECT = "aspect_wide"
        private const val SLIDER_HIDE_DELAY_MS = 5_500L
    }
}
