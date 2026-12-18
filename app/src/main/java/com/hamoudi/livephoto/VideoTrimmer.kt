package com.hamoudi.livephoto

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Re-packages a short section of the rolling camera MP4 without re-encoding.
 * The start is moved back to the nearest video key frame.
 */
object VideoTrimmer {

    data class Result(
        val file: File,
        val startUs: Long,
        val endUs: Long,
        val durationUs: Long,
        val pressUsInClip: Long
    )

    private data class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int)

    fun trim(
        input: File,
        output: File,
        pressUs: Long,
        preRollUs: Long,
        postRollUs: Long
    ): Result {
        val desiredStartUs = (pressUs - preRollUs).coerceAtLeast(0L)
        val desiredEndUs = pressUs + postRollUs
        if (output.exists()) output.delete()

        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            videoExtractor = MediaExtractor().apply { setDataSource(input.absolutePath) }
            val videoTrack = findTrack(videoExtractor, "video/")
            require(videoTrack >= 0) { "No video track in recording" }
            videoExtractor.selectTrack(videoTrack)
            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            val rotation = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                videoFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else {
                readRotation(input)
            }
            val normalizedRotation = ((rotation % 360) + 360) % 360
            val frameRate = if (videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 240)
            } else {
                30
            }
            val frameDurationUs = (1_000_000.0 / frameRate).roundToInt().toLong()
                .coerceAtLeast(1L)

            val videoBuffer = allocateBuffer(videoFormat)
            val firstVideo = readFirstSyncSample(videoExtractor, videoBuffer, desiredStartUs)
                ?: error("No video key frame found")
            val actualStartUs = firstVideo.ptsUs

            var firstAudio: Sample? = null
            var audioBuffer: ByteBuffer? = null
            var audioOutTrackIndex = -1

            val candidateAudio = MediaExtractor().apply {
                setDataSource(input.absolutePath)
            }
            val audioTrack = findTrack(candidateAudio, "audio/")
            if (audioTrack >= 0) {
                candidateAudio.selectTrack(audioTrack)
                val audioFormat = candidateAudio.getTrackFormat(audioTrack)
                val buffer = allocateBuffer(audioFormat)
                val sample = readFirstSampleAtOrAfter(
                    candidateAudio,
                    buffer,
                    actualStartUs,
                    desiredEndUs
                )
                if (sample != null) {
                    firstAudio = sample
                    audioBuffer = buffer
                    audioExtractor = candidateAudio
                } else {
                    candidateAudio.release()
                }
            } else {
                candidateAudio.release()
            }

            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (normalizedRotation != 0 && normalizedRotation % 90 == 0) {
                muxer.setOrientationHint(normalizedRotation)
            }
            val outVideoTrack = muxer.addTrack(videoFormat)
            if (firstAudio != null && audioExtractor != null) {
                val format = audioExtractor.getTrackFormat(
                    findTrack(audioExtractor, "audio/")
                )
                audioOutTrackIndex = muxer.addTrack(format)
            }
            muxer.start()
            muxerStarted = true

            val clipEndLimit = max(desiredEndUs, firstVideo.ptsUs + frameDurationUs)
            var lastVideoPts = firstVideo.ptsUs
            writeSample(muxer, outVideoTrack, firstVideo, firstVideo.ptsUs - actualStartUs)

            val videoOutBuffer = allocateBuffer(videoFormat)
            while (true) {
                val size = videoExtractor.readSampleData(videoOutBuffer, 0)
                if (size < 0) break
                val pts = videoExtractor.sampleTime
                if (pts > clipEndLimit) break
                val flags = videoExtractor.sampleFlags
                videoOutBuffer.position(0)
                videoOutBuffer.limit(size)
                val info = MediaCodec.BufferInfo().apply {
                    set(0, size, pts - actualStartUs, muxerFlags(flags))
                }
                muxer.writeSampleData(outVideoTrack, videoOutBuffer, info)
                lastVideoPts = max(lastVideoPts, pts)
                videoExtractor.advance()
                if (pts >= clipEndLimit) break
            }

            if (audioOutTrackIndex >= 0 && firstAudio != null && audioExtractor != null) {
                writeSample(
                    muxer,
                    audioOutTrackIndex,
                    firstAudio,
                    (firstAudio.ptsUs - actualStartUs).coerceAtLeast(0L)
                )
                val buffer = audioBuffer!!
                while (true) {
                    val size = audioExtractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    val pts = audioExtractor.sampleTime
                    if (pts > clipEndLimit) break
                    if (pts >= actualStartUs) {
                        val flags = audioExtractor.sampleFlags
                        buffer.position(0)
                        buffer.limit(size)
                        val info = MediaCodec.BufferInfo().apply {
                            set(0, size, pts - actualStartUs, muxerFlags(flags))
                        }
                        muxer.writeSampleData(audioOutTrackIndex, buffer, info)
                    }
                    audioExtractor.advance()
                }
            }

            muxer.stop()
            muxerStarted = false
            muxer.release()
            muxer = null

            val durationUs = max(
                frameDurationUs,
                lastVideoPts - actualStartUs + frameDurationUs
            )
            val pressInClip = (pressUs - actualStartUs).coerceIn(0L, durationUs - 1L)
            return Result(
                file = output,
                startUs = actualStartUs,
                endUs = actualStartUs + durationUs,
                durationUs = durationUs,
                pressUsInClip = pressInClip
            )
        } catch (t: Throwable) {
            if (muxer != null) {
                if (muxerStarted) {
                    try {
                        muxer.stop()
                    } catch (_: Exception) {
                    }
                }
                try {
                    muxer.release()
                } catch (_: Exception) {
                }
            }
            if (output.exists()) output.delete()
            throw t
        } finally {
            try {
                videoExtractor?.release()
            } catch (_: Exception) {
            }
            try {
                audioExtractor?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun readRotation(input: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(input.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
        } catch (_: Throwable) {
            0
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun findTrack(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }

    private fun allocateBuffer(format: MediaFormat): ByteBuffer {
        val size = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(1 shl 20)
        } else {
            1 shl 20
        }
        return ByteBuffer.allocate(size)
    }

    private fun readFirstSyncSample(
        extractor: MediaExtractor,
        buffer: ByteBuffer,
        desiredStartUs: Long
    ): Sample? {
        extractor.seekTo(desiredStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        var sample = readSample(extractor, buffer)
        while (sample != null && sample.flags and MediaExtractor.SAMPLE_FLAG_SYNC == 0) {
            extractor.advance()
            sample = readSample(extractor, buffer)
        }
        if (sample != null) {
            extractor.advance()
            return sample
        }
        // Some encoders do not seek cleanly; retry from the first sample.
        extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        sample = readSample(extractor, buffer)
        while (sample != null && sample.flags and MediaExtractor.SAMPLE_FLAG_SYNC == 0) {
            extractor.advance()
            sample = readSample(extractor, buffer)
        }
        if (sample != null) extractor.advance()
        return sample
    }

    private fun readFirstSampleAtOrAfter(
        extractor: MediaExtractor,
        buffer: ByteBuffer,
        startUs: Long,
        endUs: Long
    ): Sample? {
        extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        while (true) {
            val sample = readSample(extractor, buffer) ?: return null
            if (sample.ptsUs > endUs) return null
            if (sample.ptsUs >= startUs) {
                extractor.advance()
                return sample
            }
            extractor.advance()
        }
    }

    private fun readSample(extractor: MediaExtractor, buffer: ByteBuffer): Sample? {
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) return null
        val data = ByteArray(size)
        buffer.position(0)
        buffer.get(data)
        return Sample(
            data = data,
            ptsUs = extractor.sampleTime,
            flags = extractor.sampleFlags
        )
    }

    private fun writeSample(
        muxer: MediaMuxer,
        trackIndex: Int,
        sample: Sample,
        presentationTimeUs: Long
    ) {
        val buffer = ByteBuffer.wrap(sample.data)
        val info = MediaCodec.BufferInfo().apply {
            set(0, sample.data.size, presentationTimeUs, muxerFlags(sample.flags))
        }
        muxer.writeSampleData(trackIndex, buffer, info)
    }

    private fun muxerFlags(sampleFlags: Int): Int =
        if (sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
            MediaCodec.BUFFER_FLAG_KEY_FRAME
        } else {
            0
        }
}
