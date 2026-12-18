package com.hamoudi.livephoto

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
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
 * Owns the CameraX use cases and the rolling pre-roll recording.
 *
 * The camera records short rolling segments (max [ROLL_SEGMENT_MS]). When the
 * user taps, the current segment is stopped after the post-roll, then trimmed
 * with [VideoTrimmer] to keep [PRE_ROLL_US] before and [POST_ROLL_US] after
 * the tap. A full-resolution still is captured at the same moment when the
 * device supports Preview + ImageCapture + VideoCapture together.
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

    var audioEnabled: Boolean = true
    val isRunning: Boolean get() = started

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
        captureInProgress = false
        rotating = false
        consecutiveFailures = 0
        activeRecording = null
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
        captureInProgress = false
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
        if (!started || captureInProgress || activeRecording != null) return
        startRollingSegment()
    }

    fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        try {
            val point = previewView.meteringPointFactory.createPoint(x, y)
            val action = FocusMeteringAction.Builder(point).build()
            cam.cameraControl.startFocusAndMetering(action)
        } catch (_: Exception) {
        }
    }

    fun capture() {
        if (!started || captureInProgress) return
        val recording = activeRecording
        val currentFile = segmentFile
        if (recording == null || !segmentStarted || phase != Phase.READY || currentFile == null) {
            listener.onError(context.getString(R.string.capture_error_busy))
            return
        }
        val elapsed = SystemClock.elapsedRealtime() - segmentStartElapsed
        if (elapsed < PRE_ROLL_MS) {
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
                        if (elapsedPost >= POST_ROLL_MS) break
                        emit((elapsedPost.toFloat() / POST_ROLL_MS).coerceIn(0f, 1f))
                        delay(40)
                    }
                }
                delay(POST_ROLL_MS)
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
                            preRollUs = PRE_ROLL_US,
                            postRollUs = POST_ROLL_US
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
                            pressUs + POST_ROLL_US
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

    private fun bindUseCases(cameraProvider: ProcessCameraProvider) {
        cameraProvider.unbindAll()
        val selector = when {
            cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) ->
                CameraSelector.DEFAULT_BACK_CAMERA

            cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) ->
                CameraSelector.DEFAULT_FRONT_CAMERA

            else -> throw IllegalStateException("No camera available")
        }

        val previewUseCase = Preview.Builder()
            .setTargetRotation(Surface.ROTATION_0)
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val qualitySelector = QualitySelector.fromOrderedList(
            listOf(Quality.FHD, Quality.HD, Quality.SD),
            FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
        )
        val newRecorder = Recorder.Builder()
            .setQualitySelector(qualitySelector)
            .build()
        val videoUseCase = VideoCapture.withOutput(newRecorder)
        videoUseCase.targetRotation = Surface.ROTATION_0

        val imageUseCase = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setJpegQuality(100)
            .setTargetRotation(Surface.ROTATION_0)
            .build()

        preview = previewUseCase
        recorder = newRecorder
        videoCapture = videoUseCase

        try {
            camera = cameraProvider.bindToLifecycle(
                lifecycleOwner,
                selector,
                previewUseCase,
                imageUseCase,
                videoUseCase
            )
            imageCapture = imageUseCase
            fullRes = true
        } catch (_: Throwable) {
            cameraProvider.unbindAll()
            camera = cameraProvider.bindToLifecycle(
                lifecycleOwner,
                selector,
                previewUseCase,
                videoUseCase
            )
            imageCapture = null
            fullRes = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRollingSegment() {
        if (!started || captureInProgress || activeRecording != null) return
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
                val progress = (elapsed.toFloat() / PRE_ROLL_MS).coerceIn(0f, 1f)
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
        const val PRE_ROLL_MS = 1_500L
        const val POST_ROLL_MS = 1_500L
        const val PRE_ROLL_US = PRE_ROLL_MS * 1000L
        const val POST_ROLL_US = POST_ROLL_MS * 1000L
        const val ROLL_SEGMENT_MS = 20_000L
    }
}
