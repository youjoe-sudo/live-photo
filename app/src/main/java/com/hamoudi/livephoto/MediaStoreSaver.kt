package com.hamoudi.livephoto

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Saves the finished Motion Photo into the shared Pictures collection.
 * No storage permission is needed on API 29+.
 */
object MediaStoreSaver {

    data class Saved(
        val uri: Uri,
        val displayName: String,
        val relativePath: String
    )

    private const val ALBUM = "MotionPhoto"
    private const val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"
    private const val MOTION_FLAG = "GCamera:MotionPhoto=\"1\""

    fun save(context: Context, bytes: ByteArray, baseName: String, videoLength: Long): Saved {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val relativePath = Environment.DIRECTORY_PICTURES + "/" + ALBUM

        var lastError: Throwable? = null
        for (attempt in 0 until 3) {
            val base = if (attempt == 0) baseName else "${baseName}_${System.currentTimeMillis() % 1000}"
            val requestedName = uniqueDisplayName(resolver, base, relativePath)
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, requestedName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
                put(MediaStore.Images.Media.IS_PENDING, 1)
                put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            }

            val uri = resolver.insert(collection, values)
            if (uri == null) {
                lastError = IOException("MediaStore refused to create the file")
                continue
            }

            try {
                val stream = resolver.openOutputStream(uri, "w")
                    ?: throw IOException("Cannot open the output stream")
                stream.use {
                    it.write(bytes)
                    it.flush()
                }

                val actualName = queryDisplayName(resolver, uri)
                if (actualName != null && actualName != requestedName) {
                    // MediaStore renamed a duplicate. The name must end with MP.jpg,
                    // so remove it and try a different unique name.
                    resolver.delete(uri, null, null)
                    lastError = IOException("MediaStore renamed the file to $actualName")
                    continue
                }

                val done = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)

                if (!verifySaved(context, uri, videoLength)) {
                    resolver.delete(uri, null, null)
                    throw IOException("Saved file failed verification")
                }

                return Saved(
                    uri = uri,
                    displayName = actualName ?: requestedName,
                    relativePath = relativePath
                )
            } catch (t: Throwable) {
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
                if (t is IOException) throw t
                lastError = t
            }
        }
        throw IOException("Could not save the Motion Photo", lastError)
    }

    /**
     * Reads the file back from MediaStore and checks the XMP at the start and
     * the MP4 ftyp box at the calculated offset.
     */
    fun verifySaved(context: Context, uri: Uri, videoLength: Long): Boolean {
        if (videoLength <= 0L) return false
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return false
        try {
            val channel = FileInputStream(pfd.fileDescriptor).channel
            val size = channel.size()
            if (size <= 0L || videoLength > size) return false

            val offset = size - videoLength
            val head = ByteBuffer.allocate(8)
            var read = 0
            while (read < 8) {
                val n = channel.read(head, offset + read)
                if (n <= 0) break
                read += n
            }
            if (read < 8) return false
            val tail = head.array()

            val boxSize = ((tail[0].toLong() and 0xFF) shl 24) or
                ((tail[1].toLong() and 0xFF) shl 16) or
                ((tail[2].toLong() and 0xFF) shl 8) or
                (tail[3].toLong() and 0xFF)
            val type = String(tail, 4, 4, Charsets.US_ASCII)
            if (boxSize < 8 || boxSize > videoLength || type != "ftyp") return false

            val headerSize = minOf(size, 256L * 1024L).toInt()
            val header = ByteArray(headerSize)
            val headerBuffer = ByteBuffer.wrap(header)
            var headerRead = 0
            while (headerRead < headerSize) {
                val n = channel.read(headerBuffer, headerRead.toLong())
                if (n <= 0) break
                headerRead += n
            }
            return headerRead == headerSize &&
                containsAscii(header, XMP_HEADER.toByteArray(Charsets.US_ASCII)) &&
                containsAscii(header, MOTION_FLAG.toByteArray(Charsets.US_ASCII)) &&
                containsAscii(
                    header,
                    "Item:Length=\"$videoLength\"".toByteArray(Charsets.US_ASCII)
                )
        } catch (_: Throwable) {
            return false
        } finally {
            try {
                pfd.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun uniqueDisplayName(
        resolver: android.content.ContentResolver,
        baseName: String,
        relativePath: String
    ): String {
        for (i in 1..99) {
            val suffix = if (i == 1) "" else "_$i"
            val candidate = "${baseName}${suffix}MP.jpg"
            if (!exists(resolver, candidate, relativePath)) return candidate
        }
        return "${baseName}_${System.currentTimeMillis() % 100000}MP.jpg"
    }

    private fun exists(
        resolver: android.content.ContentResolver,
        displayName: String,
        relativePath: String
    ): Boolean {
        val projection = arrayOf(MediaStore.Images.Media._ID)
        val selection = "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND " +
            "${MediaStore.Images.Media.RELATIVE_PATH} = ?"
        val args = arrayOf(displayName, "$relativePath/")
        resolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            args,
            null
        )?.use { cursor ->
            return cursor.moveToFirst()
        }
        // Also try without the trailing slash because some vendors store it differently.
        val args2 = arrayOf(displayName, relativePath)
        resolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            args2,
            null
        )?.use { cursor ->
            return cursor.moveToFirst()
        }
        return false
    }

    private fun queryDisplayName(
        resolver: android.content.ContentResolver,
        uri: Uri
    ): String? {
        resolver.query(
            uri,
            arrayOf(MediaStore.Images.Media.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getString(0)
        }
        return null
    }

    private fun containsAscii(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        val last = haystack.size - needle.size
        outer@ for (i in 0..last) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }
}
