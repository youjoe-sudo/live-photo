package com.hamoudi.livephoto

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Range
import android.view.Surface
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Owns the CameraX use cases, focus/exposure controls, camera switching and
 * the rolling pre-roll recording.
 *
 * The camera records short rolling segments (max [ROLL_SEGMENT_MS]). When the
 * user taps, the current segment is stopped after the configured post-roll,
 * then trimmed with [VideoTrimmer] to keep half of [durationSeconds] before
 * and half after the tap. A full-resolution still is captured at the same
 * moment when the device supports Preview + ImageCapture + VideoCapture.
 */
class CaptureController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    private val listener: Listener
) {

    interface Listener {
        fun onStateChanged(state: UiState)
        fun onCaptureReady(result: CaptureResult)
        fun onError(message: String)
        fun onCameraInfoChanged(info: CameraUiInfo) {}
    }

    enum class Phase { IDLE, PREPARING, READY, CAPTURING, PROCESSING }

    data class UiState(
        val phase: Phase,
        val progress: Float,
        val fullRes: Boolean,
        val audio: Boolean
    )

    data class CaptureResult(
        val videoPath: String,
        val stillPath: String?,
        val pressUs: Long,
        val durationUs: Long,
        val fullRes: Boolean,
        val baseName: String,
        val audio: Boolean
    )

    data class CameraUiInfo(
        val lensFacing: Int,
        val hasFront: Boolean,
        val hasBack: Boolean,
        val exposureSupported: Boolean
    )

    data class FocusResult(
        val meteringStarted: Boolean,
        val focusSupported: Boolean,
        val exposureSupported: Boolean,
        val exposureMin: Int,
        val exposureMax: Int,
        val exposureStepEv: Float,
        val exposureIndex: Int
    )

    var audioEnabled: Boolean = true

    enum class FlashMode { OFF, ON, TORCH }

    /** Off, fires with the photo, or lit for the whole session. */
    var flashMode: FlashMode = FlashMode.OFF

    /** 4:3 keeps the whole sensor; 16:9 is the cropped frame. Preview, still and clip share it. */
    var wideAspect: Boolean = false
    val isRunning: Boolean get() = started

    /** Total Live Photo duration in seconds. The tap sits in the middle. */
    var durationSeconds: Int = DEFAULT_DURATION_SECONDS
        set(value) {
            val clamped = value.coerceIn(MIN_DURATION_SECONDS, MAX_DURATION_SECONDS)
            if (field == clamped) return
            field = clamped
            onDurationChanged()
        }

    private val preRollMs: Long get() = durationSeconds * 500L
    private val postRollMs: Long get() = durationSeconds * 1000L - preRollMs

    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val tempDir = File(context.cacheDir, "livephoto")

    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recorder: Recorder? = null
    private var camera: Camera? = null

    private var started = false
    private var fullRes = false
    private var scope: CoroutineScope? = null
    private var phase = Phase.IDLE

    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var hasFront = false
    private var hasBack = false
    private var exposureIndex = 0
    private var cameraGeneration = 0
    private var switching = false

    private var sessionId = 0
    private var activeGeneration = 0
    private var activeRecording: Recording? = null
    private var segmentFile: File? = null
    private var segmentStarted = false
    private var segmentStartElapsed = 0L
    private var rotating = false
    private var captureInProgress = false
    private var consecutiveFailures = 0

    private var tickerJob: Job? = null
    private var rotateJob: Job? = null
    private var captureJob: Job? = null
    private var pendingStop: CompletableDeferred<File>? = null
    private var pendingStill: CompletableDeferred<File?>? = null

    fun start() {
        if (started) return
        started = true
        val session = ++sessionId
        activeGeneration++
        cameraGeneration++
        captureInProgress = false
        switching = false
        rotating = false
        consecutiveFailures = 0
        activeRecording = null
        segmentFile = null
        segmentStarted = false
        fullRes = false
        phase = Phase.PREPARING
        tempDir.mkdirs()
        cleanupTempDir()
        emit(0f)

        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!started || session != sessionId) return@addListener
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                bindUseCases(cameraProvider)
                applyExposureReset()
                emitCameraInfo()
                startRollingSegment()
            } catch (_: Throwable) {
                stop()
                listener.onError(context.getString(R.string.capture_error_generic))
            }
        }, mainExecutor)
    }

    fun stop() {
        if (!started && activeRecording == null && scope == null) return
        started = false
        sessionId++
        activeGeneration++
        cameraGeneration++
        captureInProgress = false
        switching = false
        rotating = false
        phase = Phase.IDLE
        tickerJob?.cancel()
        rotateJob?.cancel()
        captureJob?.cancel()
        tickerJob = null
        rotateJob = null
        captureJob = null

        pendingStop?.let {
            if (!it.isCompleted) it.completeExceptionally(CancellationException("Stopped"))
        }
        pendingStop = null
        pendingStill?.let {
            if (!it.isCompleted) it.complete(null)
        }
        pendingStill = null

        val recording = activeRecording
        activeRecording = null
        segmentStarted = false
        if (recording != null) {
            try {
                recording.stop()
            } catch (_: Exception) {
            }
        }
        try {
            provider?.unbindAll()
        } catch (_: Exception) {
        }
        camera = null
        preview = null
        imageCapture = null
        videoCapture = null
        recorder = null
        scope?.cancel()
        scope = null
    }

    fun resumeAfterCapture() {
        if (!started || captureInProgress || switching || activeRecording != null) return
        startRollingSegment()
    }

    /** Switches between the front and rear camera safely. */
    fun switchCamera() {
        if (!started || switching || captureInProgress) return
        if (phase == Phase.CAPTURING || phase == Phase.PROCESSING) return
        val cameraProvider = provider ?: return
        val target = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
            CameraSelector.LENS_FACING_BACK
        } else {
            CameraSelector.LENS_FACING_FRONT
        }
        val available = if (target == CameraSelector.LENS_FACING_FRONT) hasFront else hasBack
        if (!available) {
            listener.onError(context.getString(R.string.camera_unavailable))
            return
        }

        switching = true
        // Invalidate every callback that belongs to the old camera.
        activeGeneration++
        cameraGeneration++
        tickerJob?.cancel()
        rotateJob?.cancel()
        tickerJob = null
        rotateJob = null
        pendingStop = null
        pendingStill = null

        val oldRecording = activeRecording
        val oldFile = segmentFile
        activeRecording = null
        segmentFile = null
        segmentStarted = false
        if (oldRecording != null) {
            try {
                oldRecording.stop()
            } catch (_: Exception) {
                oldFile?.delete()
            }
        } else {
            oldFile?.delete()
        }
        try {
            cameraProvider.unbindAll()
        } catch (_: Exception) {
        }
        camera = null
        preview = null
        imageCapture = null
        videoCapture = null
        recorder = null

        lensFacing = target
        phase = Phase.PREPARING
        emit(0f)
        try {
            bindUseCases(cameraProvider)
        } catch (_: Throwable) {
            // Roll back to the previous camera when the new one cannot bind.
            val previous = if (target == CameraSelector.LENS_FACING_FRONT) {
                CameraSelector.LENS_FACING_BACK
            } else {
                CameraSelector.LENS_FACING_FRONT
            }
            val fallbackAvailable = if (previous == CameraSelector.LENS_FACING_FRONT) hasFront else hasBack
            if (fallbackAvailable) {
                try {
                    lensFacing = previous
                    cameraProvider.unbindAll()
                    bindUseCases(cameraProvider)
                } catch (_: Throwable) {
                    switching = false
                    stop()
                    listener.onError(context.getString(R.string.capture_error_generic))
                    return
                }
            } else {
                switching = false
                stop()
                listener.onError(context.getString(R.string.capture_error_generic))
                return
            }
        }
        switching = false
        applyExposureReset()
        emitCameraInfo()
        if (started) startRollingSegment()
    }

    /**
     * Starts focus/metering at the preview point. [onStarted] reports the
     * camera capabilities for the new point; [onComplete] reports whether the
     * focus/metering action succeeded (or timed out). Both run on the main
     * thread and are ignored after a camera switch or stop.
     */
    fun focusAt(
        x: Float,
        y: Float,
        onStarted: (FocusResult) -> Unit,
        onComplete: (Boolean) -> Unit
    ) {
        val cam = camera
        if (!started || cam == null) {
            onStarted(unsupportedFocus())
            onComplete(false)
            return
        }
        val gen = cameraGeneration
        val info = cam.cameraInfo
        val state = info.exposureState
        val range = state.exposureCompensationRange
        val exposureSupported = state.isExposureCompensationSupported &&
            range.upper > range.lower
        val exposureMin = if (exposureSupported) range.lower else 0
        val exposureMax = if (exposureSupported) range.upper else 0
        val stepEv = if (exposureSupported) state.exposureCompensationStep.toFloat() else 0f
        val current = if (exposureSupported) {
            exposureIndex.coerceIn(exposureMin, exposureMax)
        } else {
            0
        }

        val point = try {
            previewView.meteringPointFactory.createPoint(x, y)
        } catch (_: Throwable) {
            null
        }
        if (point == null) {
            onStarted(
                FocusResult(false, false, exposureSupported, exposureMin, exposureMax, stepEv, current)
            )
            onComplete(false)
            return
        }

        // Prefer AF + AE + AWB, then fall back to the best supported subset.
        val candidates = listOf(
            FocusMeteringAction.Builder(point).build() to true,
            FocusMeteringAction.Builder(
                point,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
            ).build() to true,
            FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AE).build() to false,
            FocusMeteringAction.Builder(
                point,
                FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB
            ).build() to false,
            FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF).build() to true
        )
        var action: FocusMeteringAction? = null
        var focusSupported = false
        for ((candidate, includesAf) in candidates) {
            if (info.isFocusMeteringSupported(candidate)) {
                action = candidate
                focusSupported = includesAf
                break
            }
        }

        if (action == null) {
            onStarted(
                FocusResult(false, false, exposureSupported, exposureMin, exposureMax, stepEv, current)
            )
            onComplete(false)
            return
        }

        onStarted(
            FocusResult(
                meteringStarted = true,
                focusSupported = focusSupported,
                exposureSupported = exposureSupported,
                exposureMin = exposureMin,
                exposureMax = exposureMax,
                exposureStepEv = stepEv,
                exposureIndex = current
            )
        )

        val valid = { started && gen == cameraGeneration && cam === camera }
        try {
            val future = cam.cameraControl.startFocusAndMetering(action)
            future.addListener({
                val success = if (future.isCancelled) {
                    false
                } else {
                    try {
                        future.get().isFocusSuccessful
                    } catch (_: Throwable) {
                        false
                    }
                }
                if (valid()) onComplete(success)
            }, mainExecutor)
        } catch (_: Throwable) {
            if (valid()) onComplete(false)
        }
    }

    /** Clamps and applies an exposure compensation index. */
    fun setExposureIndex(index: Int): Int {
        val cam = camera ?: return exposureIndex
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return exposureIndex
        val range = state.exposureCompensationRange
        if (range.upper <= range.lower) return exposureIndex
        val clamped = index.coerceIn(range.lower, range.upper)
        if (clamped == exposureIndex) return clamped
        exposureIndex = clamped
        try {
            cam.cameraControl.setExposureCompensationIndex(clamped)
        } catch (_: Throwable) {
        }
        return clamped
    }

    fun capture() {
        if (!started || captureInProgress || switching) return
        val recording = activeRecording
        val currentFile = segmentFile
        if (recording == null || !segmentStarted || phase != Phase.READY || currentFile == null) {
            listener.onError(context.getString(R.string.capture_error_busy))
            return
        }
        val preRollMsSnapshot = preRollMs
        val postRollMsSnapshot = postRollMs
        val preRollUsSnapshot = preRollMsSnapshot * 1000L
        val postRollUsSnapshot = postRollMsSnapshot * 1000L
        val elapsed = SystemClock.elapsedRealtime() - segmentStartElapsed
        if (elapsed < preRollMsSnapshot) {
            listener.onError(context.getString(R.string.capture_error_busy))
            return
        }

        captureInProgress = true
        phase = Phase.CAPTURING
        emit(0f)
        tickerJob?.cancel()
        rotateJob?.cancel()

        val generation = activeGeneration
        val pressElapsedMs = elapsed
        val pressUs = pressElapsedMs * 1000L
        val pressWallClock = System.currentTimeMillis()

        val stillDeferred = CompletableDeferred<File?>()
        pendingStill = stillDeferred
        val capture = imageCapture
        if (fullRes && capture != null) {
            val stillFile = File(tempDir, "still_${generation}.jpg")
            val options = ImageCapture.OutputFileOptions.Builder(stillFile).build()
            try {
                capture.takePicture(
                    options,
                    mainExecutor,
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                            if (!stillDeferred.isCompleted && started && generation == activeGeneration) {
                                stillDeferred.complete(stillFile.takeIf { it.exists() && it.length() > 0L })
                            } else {
                                stillFile.delete()
                            }
                        }

                        override fun onError(exception: ImageCaptureException) {
                            if (!stillDeferred.isCompleted) stillDeferred.complete(null)
                            stillFile.delete()
                        }
                    }
                )
            } catch (_: Exception) {
                stillDeferred.complete(null)
            }
        } else {
            stillDeferred.complete(null)
        }

        val stopDeferred = CompletableDeferred<File>()
        pendingStop = stopDeferred

        val sessionScope = scope
        if (sessionScope == null) {
            captureInProgress = false
            pendingStop = null
            pendingStill = null
            return
        }
        captureJob = sessionScope.launch {
            var postTicker: Job? = null
            try {
                postTicker = launch {
                    val postStart = SystemClock.elapsedRealtime()
                    while (isActive) {
                        val elapsedPost = SystemClock.elapsedRealtime() - postStart
                        if (elapsedPost >= postRollMsSnapshot) break
                        emit((elapsedPost.toFloat() / postRollMsSnapshot).coerceIn(0f, 1f))
                        delay(40)
                    }
                }
                delay(postRollMsSnapshot)
                postTicker.cancel()
                emit(1f)

                phase = Phase.PROCESSING
                emit(1f)

                if (activeRecording != null) {
                    activeRecording?.stop()
                } else if (!stopDeferred.isCompleted) {
                    stopDeferred.complete(currentFile)
                }

                val finalizedFile = withTimeoutOrNull(8_000L) { stopDeferred.await() }
                    ?: throw IOException("Recording did not finalize in time")
                if (!finalizedFile.exists() || finalizedFile.length() <= 8L) {
                    throw IOException("Recorded video is missing")
                }

                val rawStill = withTimeoutOrNull(2_500L) { stillDeferred.await() }
                val stillFile = rawStill?.takeIf { it.exists() && it.length() > 0L }

                val trimmedOutput = File(tempDir, "clip_${generation}.mp4")
                val trimResult = withContext(Dispatchers.IO) {
                    try {
                        VideoTrimmer.trim(
                            input = finalizedFile,
                            output = trimmedOutput,
                            pressUs = pressUs,
                            preRollUs = preRollUsSnapshot,
                            postRollUs = postRollUsSnapshot
                        )
                    } catch (_: Throwable) {
                        null
                    }
                }

                val clipFile: File
                val durationUs: Long
                val pressInClip: Long
                if (trimResult != null &&
                    trimResult.file.exists() &&
                    trimResult.file.length() > 8L
                ) {
                    clipFile = trimResult.file
                    durationUs = trimResult.durationUs
                    pressInClip = trimResult.pressUsInClip
                    if (finalizedFile != clipFile && finalizedFile.exists()) {
                        finalizedFile.delete()
                    }
                } else {
                    if (trimmedOutput.exists()) trimmedOutput.delete()
                    clipFile = finalizedFile
                    durationUs = withContext(Dispatchers.IO) {
                        try {
                            FrameExtractor.getInfo(finalizedFile.absolutePath).durationUs
                        } catch (_: Throwable) {
                            pressUs + postRollUsSnapshot
                        }
                    }.coerceAtLeast(1L)
                    pressInClip = pressUs.coerceIn(0L, (durationUs - 1L).coerceAtLeast(0L))
                }

                pendingStop = null
                pendingStill = null
                captureInProgress = false
                phase = Phase.PROCESSING

                val baseName = "LIVE_" + SimpleDateFormat(
                    "yyyyMMdd_HHmmss",
                    Locale.US
                ).format(Date(pressWallClock))

                listener.onCaptureReady(
                    CaptureResult(
                        videoPath = clipFile.absolutePath,
                        stillPath = stillFile?.absolutePath,
                        pressUs = pressInClip,
                        durationUs = durationUs,
                        fullRes = stillFile != null,
                        baseName = baseName,
                        audio = audioAvailable()
                    )
                )
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                postTicker?.cancel()
                pendingStill?.let { if (!it.isCompleted) it.complete(null) }
                pendingStop = null
                pendingStill = null
                try {
                    activeRecording?.stop()
                } catch (_: Exception) {
                }
                activeRecording = null
                activeGeneration++
                captureInProgress = false
                cleanupTempDir()
                phase = Phase.PREPARING
                emit(0f)
                listener.onError(context.getString(R.string.capture_error_generic))
                if (started) startRollingSegment()
            }
        }
    }

    private fun onDurationChanged() {
        if (!started || captureInProgress || switching || !segmentStarted) return
        tickerJob?.cancel()
        val elapsed = SystemClock.elapsedRealtime() - segmentStartElapsed
        if (elapsed >= preRollMs) {
            phase = Phase.READY
            emit(1f)
        } else {
            phase = Phase.PREPARING
            emit((elapsed.toFloat() / preRollMs).coerceIn(0f, 1f))
            startReadyTicker(activeGeneration)
        }
    }

    private fun bindUseCases(cameraProvider: ProcessCameraProvider) {
        cameraProvider.unbindAll()
        hasBack = hasCameraSafe(cameraProvider, CameraSelector.DEFAULT_BACK_CAMERA)
        hasFront = hasCameraSafe(cameraProvider, CameraSelector.DEFAULT_FRONT_CAMERA)
        if (lensFacing == CameraSelector.LENS_FACING_BACK && !hasBack) {
            lensFacing = CameraSelector.LENS_FACING_FRONT
        } else if (lensFacing == CameraSelector.LENS_FACING_FRONT && !hasFront) {
            lensFacing = CameraSelector.LENS_FACING_BACK
        }
        val selector = when {
            lensFacing == CameraSelector.LENS_FACING_FRONT && hasFront ->
                CameraSelector.DEFAULT_FRONT_CAMERA

            hasBack -> CameraSelector.DEFAULT_BACK_CAMERA
            hasFront -> CameraSelector.DEFAULT_FRONT_CAMERA
            else -> throw IllegalStateException("No camera available")
        }
        lensFacing = if (selector == CameraSelector.DEFAULT_FRONT_CAMERA) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }

        val aspect = if (wideAspect) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3
        val previewUseCase = Preview.Builder()
            .setTargetRotation(Surface.ROTATION_0)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(
                        AspectRatioStrategy(aspect, AspectRatioStrategy.FALLBACK_RULE_AUTO)
                    )
                    .build()
            )
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val imageUseCase = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setJpegQuality(100)
            .setTargetRotation(Surface.ROTATION_0)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(
                        AspectRatioStrategy(aspect, AspectRatioStrategy.FALLBACK_RULE_AUTO)
                    )
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .build()
            )
            .build()

        preview = previewUseCase
        imageCapture = imageUseCase
        fullRes = false

        // Highest video quality that still leaves a full still next to it. The still is the
        // photo people look at, so it is only given up after every still-capable rung failed.
        var bound = false
        for (candidate in videoCandidates()) {
            val newRecorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(candidate.quality))
                .setAspectRatio(aspect)
                .build()
            val videoUseCase = VideoCapture.Builder(newRecorder)
                .setTargetFrameRate(Range(candidate.fps, candidate.fps))
                .build()
            videoUseCase.targetRotation = Surface.ROTATION_0
            recorder = newRecorder
            videoCapture = videoUseCase
            try {
                cameraProvider.unbindAll()
            } catch (_: Exception) {
            }
            try {
                camera = if (candidate.withStill) {
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        selector,
                        previewUseCase,
                        imageUseCase,
                        videoUseCase
                    )
                } else {
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        selector,
                        previewUseCase,
                        videoUseCase
                    )
                }
                fullRes = candidate.withStill
                bound = true
                break
            } catch (_: Throwable) {
                try {
                    cameraProvider.unbindAll()
                } catch (_: Exception) {
                }
            }
        }
        if (!bound) throw IllegalStateException("No supported camera combination")
        if (!fullRes) imageCapture = null
        applyFlash()
        cameraGeneration++
    }

    private data class VideoCandidate(val quality: Quality, val fps: Int, val withStill: Boolean)

    private fun videoCandidates(): List<VideoCandidate> {
        val list = ArrayList<VideoCandidate>()
        for (quality in listOf(Quality.UHD, Quality.FHD, Quality.HD)) {
            list.add(VideoCandidate(quality, 60, true))
            list.add(VideoCandidate(quality, 30, true))
        }
        list.add(VideoCandidate(Quality.FHD, 30, false))
        list.add(VideoCandidate(Quality.HD, 30, false))
        return list
    }

    /** Applies the flash mode to the bound camera and to the still capture. */
    private fun applyFlash() {
        val cam = camera ?: return
        val hasFlash = cam.cameraInfo.hasFlashUnit()
        if (hasFlash) {
            cam.cameraControl.enableTorch(flashMode == FlashMode.TORCH)
        }
        imageCapture?.flashMode =
            if (flashMode == FlashMode.ON && hasFlash) ImageCapture.FLASH_MODE_ON
            else ImageCapture.FLASH_MODE_OFF
    }

    fun updateFlashMode(mode: FlashMode) {
        flashMode = mode
        applyFlash()
    }

    /** Rebuilds the session so preview, still and clip move to the other aspect ratio. */
    fun setAspect(wide: Boolean) {
        if (wide == wideAspect) return
        wideAspect = wide
        if (!started || switching || captureInProgress) return
        if (phase == Phase.CAPTURING || phase == Phase.PROCESSING) return
        val cameraProvider = provider ?: return

        switching = true
        activeGeneration++
        cameraGeneration++
        tickerJob?.cancel()
        rotateJob?.cancel()
        tickerJob = null
        rotateJob = null
        pendingStop = null
        pendingStill = null

        val oldRecording = activeRecording
        val oldFile = segmentFile
        activeRecording = null
        segmentFile = null
        segmentStarted = false
        if (oldRecording != null) {
            try {
                oldRecording.stop()
            } catch (_: Exception) {
                oldFile?.delete()
            }
        } else {
            oldFile?.delete()
        }
        try {
            cameraProvider.unbindAll()
        } catch (_: Exception) {
        }
        camera = null
        preview = null
        imageCapture = null
        videoCapture = null
        recorder = null

        phase = Phase.PREPARING
        emit(0f)
        try {
            bindUseCases(cameraProvider)
        } catch (_: Throwable) {
            switching = false
            listener.onError(context.getString(R.string.capture_error_generic))
            return
        }
        switching = false
        applyExposureReset()
        emitCameraInfo()
        if (started) startRollingSegment()
    }

    private fun hasCameraSafe(
        cameraProvider: ProcessCameraProvider,
        selector: CameraSelector
    ): Boolean = try {
        cameraProvider.hasCamera(selector)
    } catch (_: Throwable) {
        false
    }

    private fun applyExposureReset() {
        exposureIndex = 0
        val cam = camera ?: return
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return
        val range = state.exposureCompensationRange
        if (range.upper <= range.lower) return
        val zero = 0.coerceIn(range.lower, range.upper)
        exposureIndex = zero
        try {
            cam.cameraControl.setExposureCompensationIndex(zero)
        } catch (_: Throwable) {
        }
    }

    private fun emitCameraInfo() {
        val cam = camera
        val state = cam?.cameraInfo?.exposureState
        val exposureSupported = state != null &&
            state.isExposureCompensationSupported &&
            state.exposureCompensationRange.upper > state.exposureCompensationRange.lower
        listener.onCameraInfoChanged(
            CameraUiInfo(
                lensFacing = lensFacing,
                hasFront = hasFront,
                hasBack = hasBack,
                exposureSupported = exposureSupported
            )
        )
    }

    @SuppressLint("MissingPermission")
    private fun startRollingSegment() {
        if (!started || captureInProgress || switching || activeRecording != null) return
        val rec = recorder ?: return
        tempDir.mkdirs()
        val generation = ++activeGeneration
        val file = File(tempDir, "roll_${generation}.mp4")
        if (file.exists()) file.delete()
        segmentFile = file
        segmentStarted = false
        rotating = false
        phase = Phase.PREPARING
        emit(0f)

        try {
            var pending = rec.prepareRecording(
                context,
                FileOutputOptions.Builder(file).build()
            )
            if (audioEnabled && hasAudioPermission()) {
                pending = pending.withAudioEnabled()
            }
            activeRecording = pending.start(mainExecutor) { event ->
                onRecordingEvent(generation, file, event)
            }
        } catch (_: Throwable) {
            activeRecording = null
            scheduleRollingRetry()
        }
    }

    private fun onRecordingEvent(generation: Int, file: File, event: VideoRecordEvent) {
        if (generation != activeGeneration) {
            file.delete()
            return
        }
        when (event) {
            is VideoRecordEvent.Start -> {
                if (!started) return
                consecutiveFailures = 0
                segmentStarted = true
                segmentStartElapsed = SystemClock.elapsedRealtime()
                if (!captureInProgress) {
                    startReadyTicker(generation)
                    scheduleRotation(generation)
                }
            }

            is VideoRecordEvent.Finalize -> {
                val stopDeferred = pendingStop
                if (activeRecording != null) {
                    activeRecording = null
                }
                segmentStarted = false
                tickerJob?.cancel()
                rotateJob?.cancel()

                if (stopDeferred != null && !stopDeferred.isCompleted) {
                    if (event.error != VideoRecordEvent.Finalize.ERROR_NONE) {
                        stopDeferred.completeExceptionally(
                            IOException("Recording failed with code ${event.error}")
                        )
                    } else {
                        stopDeferred.complete(file)
                    }
                    return
                }

                if (!started || captureInProgress) {
                    if (!captureInProgress) file.delete()
                    return
                }

                if (rotating) {
                    rotating = false
                    file.delete()
                    startRollingSegment()
                    return
                }

                // Unexpected finalize while idle: clean up and retry a few times.
                file.delete()
                scheduleRollingRetry()
            }
        }
    }

    private fun startReadyTicker(generation: Int) {
        tickerJob?.cancel()
        val sessionScope = scope ?: return
        tickerJob = sessionScope.launch {
            while (isActive && started && generation == activeGeneration && !captureInProgress) {
                val elapsed = SystemClock.elapsedRealtime() - segmentStartElapsed
                val progress = (elapsed.toFloat() / preRollMs).coerceIn(0f, 1f)
                if (progress >= 1f) {
                    phase = Phase.READY
                    emit(1f)
                    break
                }
                phase = Phase.PREPARING
                emit(progress)
                delay(50)
            }
        }
    }

    private fun scheduleRotation(generation: Int) {
        rotateJob?.cancel()
        val sessionScope = scope ?: return
        rotateJob = sessionScope.launch {
            delay(ROLL_SEGMENT_MS)
            if (started && !captureInProgress && generation == activeGeneration &&
                activeRecording != null && segmentStarted
            ) {
                rotating = true
                phase = Phase.PREPARING
                emit(0f)
                try {
                    activeRecording?.stop()
                } catch (_: Exception) {
                    rotating = false
                    activeRecording = null
                    fileForGeneration(generation)?.delete()
                    startRollingSegment()
                }
            }
        }
    }

    private fun scheduleRollingRetry() {
        if (!started) return
        consecutiveFailures++
        if (consecutiveFailures > 3) {
            phase = Phase.IDLE
            listener.onError(context.getString(R.string.capture_error_generic))
            return
        }
        val sessionScope = scope ?: return
        rotateJob?.cancel()
        rotateJob = sessionScope.launch {
            delay(600L)
            if (started && !captureInProgress && activeRecording == null) {
                startRollingSegment()
            }
        }
    }

    private fun fileForGeneration(generation: Int): File? =
        if (generation == activeGeneration) segmentFile else null

    private fun unsupportedFocus(): FocusResult =
        FocusResult(false, false, false, 0, 0, 0f, 0)

    private fun audioAvailable(): Boolean = audioEnabled && hasAudioPermission()

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    private fun emit(progress: Float) {
        listener.onStateChanged(
            UiState(
                phase = phase,
                progress = progress.coerceIn(0f, 1f),
                fullRes = fullRes,
                audio = audioAvailable()
            )
        )
    }

    private fun cleanupTempDir() {
        try {
            tempDir.listFiles()?.forEach { it.delete() }
        } catch (_: Exception) {
        }
    }

    companion object {
        const val MIN_DURATION_SECONDS = 2
        const val MAX_DURATION_SECONDS = 10
        const val DEFAULT_DURATION_SECONDS = 3
        const val ROLL_SEGMENT_MS = 20_000L
    }
}
