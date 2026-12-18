package com.hamoudi.livephoto

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import com.hamoudi.livephoto.databinding.ActivityCoverPickerBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class CoverPickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCoverPickerBinding

    private var videoPath: String = ""
    private var stillPath: String? = null
    private var pressUs: Long = 0L
    private var durationUs: Long = 1L
    private var baseName: String = ""
    private var selectedTimeUs: Long = 0L
    private var isDefaultSelection: Boolean = false
    private var isSaving: Boolean = false

    private var stillPreviewBitmap: Bitmap? = null
    private var previewJob: Job? = null
    private var previewRequestId: Int = 0

    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (isSaving) return
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCoverPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.previewContainer.clipToOutline = true

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val insetsController = WindowInsetsControllerCompat(window, binding.root)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false
        applyInsets()

        videoPath = intent.getStringExtra(EXTRA_VIDEO_PATH).orEmpty()
        stillPath = intent.getStringExtra(EXTRA_STILL_PATH)
            ?.takeIf { it.isNotBlank() && File(it).let { f -> f.exists() && f.length() > 0L } }
        durationUs = intent.getLongExtra(EXTRA_DURATION_US, 1L).coerceAtLeast(1L)
        pressUs = intent.getLongExtra(EXTRA_PRESS_US, 0L)
            .coerceIn(0L, (durationUs - 1L).coerceAtLeast(0L))
        baseName = intent.getStringExtra(EXTRA_BASE_NAME).orEmpty().ifBlank {
            "LIVE_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        }

        if (videoPath.isBlank() || !File(videoPath).let { it.exists() && it.length() > 8L }) {
            Toast.makeText(this, R.string.picker_error_missing, Toast.LENGTH_SHORT).show()
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        onBackPressedDispatcher.addCallback(this, backCallback)

        binding.timeStart.text = getString(R.string.time_zero)
        binding.timeEnd.text = formatTime(durationUs)
        binding.currentTime.text = formatTime(pressUs)

        binding.backButton.setOnClickListener { backCallback.handleOnBackPressed() }
        binding.backTextButton.setOnClickListener { backCallback.handleOnBackPressed() }
        binding.saveButton.setOnClickListener { saveMotionPhoto() }

        binding.seekBar.max = SEEK_MAX
        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) applyProgress(progress, immediate = false)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                applyProgress(seekBar?.progress ?: 0, immediate = true)
            }
        })

        binding.filmstrip.setOnScrubListener { fraction ->
            applyProgress((fraction * SEEK_MAX).roundToInt(), immediate = false)
        }

        loadContent()
    }

    private fun loadContent() {
        binding.previewLoading.isVisible = true
        val defaultProgress = ((pressUs.toDouble() / durationUs.toDouble()) * SEEK_MAX)
            .roundToInt()
            .coerceIn(0, SEEK_MAX)

        lifecycleScope.launch {
            val decodedStill = withContext(Dispatchers.IO) {
                stillPath?.let { FrameExtractor.decodeStill(it, 1440) }
            }
            if (isFinishing || isDestroyed) {
                decodedStill?.recycle()
                return@launch
            }
            stillPreviewBitmap = decodedStill
            applyProgress(defaultProgress, immediate = true)
        }

        lifecycleScope.launch {
            val frames = withContext(Dispatchers.IO) {
                try {
                    FrameExtractor.extractThumbnails(videoPath, FRAME_COUNT, 150)
                } catch (_: Throwable) {
                    emptyList()
                }
            }
            if (isFinishing || isDestroyed) return@launch
            binding.filmstrip.setFrames(frames)
            binding.filmstrip.setProgress(binding.seekBar.progress / SEEK_MAX.toFloat())
        }
    }

    private fun applyProgress(progress: Int, immediate: Boolean) {
        if (isSaving) return
        val clamped = progress.coerceIn(0, SEEK_MAX)
        if (binding.seekBar.progress != clamped) {
            binding.seekBar.progress = clamped
        }
        val fraction = clamped / SEEK_MAX.toFloat()
        binding.filmstrip.setProgress(fraction)

        selectedTimeUs = (durationUs * fraction.toDouble()).toLong()
            .coerceIn(0L, (durationUs - 1L).coerceAtLeast(0L))
        isDefaultSelection = stillPath != null &&
            abs(selectedTimeUs - pressUs) <= DEFAULT_TOLERANCE_US

        binding.currentTime.text = formatTime(selectedTimeUs)
        binding.frameBadge.setText(
            if (isDefaultSelection) R.string.badge_original else R.string.badge_frame
        )

        schedulePreview(selectedTimeUs, isDefaultSelection, immediate)
    }

    private fun schedulePreview(timeUs: Long, useStill: Boolean, immediate: Boolean) {
        previewJob?.cancel()
        val requestId = ++previewRequestId
        binding.previewLoading.isVisible = true
        previewJob = lifecycleScope.launch {
            if (!immediate) delay(65)
            val bitmap = withContext(Dispatchers.IO) {
                if (useStill) {
                    stillPreviewBitmap?.takeIf { !it.isRecycled }
                        ?: FrameExtractor.extractFrame(videoPath, timeUs, 1440)
                } else {
                    FrameExtractor.extractFrame(videoPath, timeUs, 1440)
                }
            }
            if (requestId != previewRequestId || isFinishing || isDestroyed) return@launch
            binding.previewLoading.isVisible = false
            if (bitmap != null && !bitmap.isRecycled) {
                binding.previewImage.setImageBitmap(bitmap)
            }
        }
    }

    private fun saveMotionPhoto() {
        if (isSaving) return
        val useStill = isDefaultSelection && stillPath != null
        val timeUs = selectedTimeUs
        val presentationUs = if (useStill) pressUs else timeUs
        binding.pickerRoot.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
        setSaving(true)

        lifecycleScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    val stillBytes = buildStillBytes(useStill, timeUs)
                    val videoFile = File(videoPath)
                    if (!videoFile.exists() || videoFile.length() <= 8L) {
                        throw IOException("Video file is missing")
                    }
                    val videoBytes = videoFile.readBytes()
                    val motionPhoto = MotionPhotoWriter.build(
                        stillJpeg = stillBytes,
                        video = videoBytes,
                        presentationUs = presentationUs
                    )
                    MediaStoreSaver.save(
                        context = applicationContext,
                        bytes = motionPhoto,
                        baseName = baseName,
                        videoLength = videoBytes.size.toLong()
                    )
                }
                isSaving = false
                Toast.makeText(
                    this@CoverPickerActivity,
                    R.string.picker_saved_toast,
                    Toast.LENGTH_SHORT
                ).show()
                val data = Intent().apply {
                    putExtra(EXTRA_SAVED_URI, saved.uri.toString())
                    putExtra(EXTRA_DISPLAY_NAME, saved.displayName)
                }
                setResult(RESULT_OK, data)
                finish()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                setSaving(false)
                Snackbar.make(
                    binding.pickerRoot,
                    R.string.picker_error_save,
                    Snackbar.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun buildStillBytes(useStill: Boolean, timeUs: Long): ByteArray {
        if (useStill) {
            val source = stillPath
            if (source != null) {
                try {
                    val file = File(source)
                    if (file.exists() && file.length() > 0L) {
                        return file.readBytes()
                    }
                } catch (_: Throwable) {
                    // Fall through to a frame from the video.
                }
            }
        }
        val frame = FrameExtractor.extractFrame(videoPath, timeUs, maxWidth = null)
            ?: throw IOException("Could not extract the selected frame")
        try {
            val out = ByteArrayOutputStream()
            val ok = frame.compress(Bitmap.CompressFormat.JPEG, 96, out)
            if (!ok) throw IOException("Could not encode the selected frame")
            return out.toByteArray()
        } finally {
            frame.recycle()
        }
    }

    private fun setSaving(saving: Boolean) {
        isSaving = saving
        binding.savingOverlay.isVisible = saving
        binding.saveButton.isEnabled = !saving
        binding.backButton.isEnabled = !saving
        binding.backTextButton.isEnabled = !saving
        binding.seekBar.isEnabled = !saving
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.pickerRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            binding.pickerTopBar.updatePadding(top = dp(12) + bars.top)
            binding.pickerBottom.updatePadding(bottom = dp(18) + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.pickerRoot)
    }

    private fun formatTime(us: Long): String {
        val totalTenths = (us / 100_000.0).roundToInt().toLong().coerceAtLeast(0L)
        val minutes = totalTenths / 600L
        val secondsTenths = totalTenths % 600L
        val seconds = secondsTenths / 10L
        val tenth = secondsTenths % 10L
        return String.format(Locale.US, "%d:%02d.%d", minutes, seconds, tenth)
    }

    override fun onDestroy() {
        previewJob?.cancel()
        if (isFinishing) {
            try {
                File(videoPath).delete()
            } catch (_: Exception) {
            }
            try {
                stillPath?.let { File(it).delete() }
            } catch (_: Exception) {
            }
        }
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_VIDEO_PATH = "video_path"
        const val EXTRA_STILL_PATH = "still_path"
        const val EXTRA_PRESS_US = "press_us"
        const val EXTRA_DURATION_US = "duration_us"
        const val EXTRA_BASE_NAME = "base_name"
        const val EXTRA_FULL_RES = "full_res"
        const val EXTRA_AUDIO = "audio"
        const val EXTRA_SAVED_URI = "saved_uri"
        const val EXTRA_DISPLAY_NAME = "display_name"

        private const val SEEK_MAX = 1000
        private const val FRAME_COUNT = 12
        private const val DEFAULT_TOLERANCE_US = 70_000L
    }
}
