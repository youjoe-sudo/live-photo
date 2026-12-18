package com.hamoudi.livephoto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import kotlin.math.max
import kotlin.math.roundToInt

object FrameExtractor {

    data class VideoInfo(
        val durationUs: Long,
        val displayWidth: Int,
        val displayHeight: Int,
        val rotation: Int
    )

    fun getInfo(videoPath: String): VideoInfo {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoPath)
            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            var width = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            var height = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val rotation = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            if (rotation == 90 || rotation == 270) {
                val tmp = width
                width = height
                height = tmp
            }
            return VideoInfo(
                durationUs = (durationMs * 1000L).coerceAtLeast(1L),
                displayWidth = width,
                displayHeight = height,
                rotation = rotation
            )
        } finally {
            retriever.release()
        }
    }

    /**
     * Extracts the frame nearest to [timeUs]. The framework retriever applies
     * the video rotation metadata to the returned bitmap.
     */
    fun extractFrame(videoPath: String, timeUs: Long, maxWidth: Int? = null): Bitmap? {
        val info = try {
            getInfo(videoPath)
        } catch (_: Throwable) {
            return null
        }
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoPath)
            val safeTime = timeUs.coerceIn(0L, (info.durationUs - 1L).coerceAtLeast(0L))
            if (maxWidth != null && info.displayWidth > 0 && info.displayHeight > 0) {
                val scale = minOf(1f, maxWidth.toFloat() / info.displayWidth.toFloat())
                val dstW = max(1, (info.displayWidth * scale).roundToInt())
                val dstH = max(1, (info.displayHeight * scale).roundToInt())
                val scaled = try {
                    retriever.getScaledFrameAtTime(
                        safeTime,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        dstW,
                        dstH
                    )
                } catch (_: Exception) {
                    null
                }
                if (scaled != null) return scaled
            }
            return try {
                retriever.getFrameAtTime(safeTime, MediaMetadataRetriever.OPTION_CLOSEST)
            } catch (_: Exception) {
                null
            } ?: try {
                retriever.getFrameAtTime(safeTime, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } catch (_: Exception) {
                null
            }
        } catch (_: Exception) {
            return null
        } finally {
            retriever.release()
        }
    }

    fun extractThumbnails(
        videoPath: String,
        count: Int,
        targetWidth: Int = 150
    ): List<Bitmap?> {
        if (count <= 0) return emptyList()
        val info = try {
            getInfo(videoPath)
        } catch (_: Throwable) {
            return emptyList()
        }
        val retriever = MediaMetadataRetriever()
        val frames = ArrayList<Bitmap?>(count)
        try {
            retriever.setDataSource(videoPath)
            val aspect = if (info.displayWidth > 0) {
                info.displayHeight.toFloat() / info.displayWidth.toFloat()
            } else {
                16f / 9f
            }
            val dstW = targetWidth
            val dstH = max(1, (targetWidth * aspect).roundToInt())
            for (i in 0 until count) {
                val fraction = (i + 0.5f) / count.toFloat()
                val timeUs = (info.durationUs * fraction).toLong()
                    .coerceIn(0L, (info.durationUs - 1L).coerceAtLeast(0L))
                val frame = try {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        dstW,
                        dstH
                    )
                } catch (_: Exception) {
                    null
                } ?: try {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        dstW,
                        dstH
                    )
                } catch (_: Exception) {
                    null
                }
                frames.add(frame)
            }
        } catch (_: Exception) {
            while (frames.size < count) frames.add(null)
        } finally {
            retriever.release()
        }
        return frames
    }

    fun decodeStill(path: String, maxWidth: Int = 1440): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= maxWidth ||
                bounds.outHeight / (sample * 2) >= maxWidth
            ) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(path, opts) ?: return null
            applyExifOrientation(path, decoded)
        } catch (_: Throwable) {
            null
        }
    }

    private fun applyExifOrientation(path: String, bitmap: Bitmap): Bitmap {
        return try {
            val exif = android.media.ExifInterface(path)
            val orientation = exif.getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL
            )
            val matrix = android.graphics.Matrix()
            when (orientation) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                android.media.ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                android.media.ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }
                else -> return bitmap
            }
            val rotated = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
            )
            if (rotated !== bitmap) bitmap.recycle()
            rotated
        } catch (_: Throwable) {
            bitmap
        }
    }
}
