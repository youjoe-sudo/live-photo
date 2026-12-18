package com.hamoudi.livephoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionPhotoWriterTest {

    @Test
    fun xmpContainsBothModernAndLegacyFields() {
        val xmp = MotionPhotoWriter.buildXmp(123456L, 1500000L)
        assertTrue(xmp.contains("GCamera:MotionPhoto=\"1\""))
        assertTrue(xmp.contains("GCamera:MotionPhotoPresentationTimestampUs=\"1500000\""))
        assertTrue(xmp.contains("GCamera:MicroVideoOffset=\"123456\""))
        assertTrue(xmp.contains("Item:Length=\"123456\""))
        assertTrue(xmp.contains("Item:Semantic=\"MotionPhoto\""))
        assertTrue(xmp.contains("Item:Semantic=\"Primary\""))
    }

    @Test
    fun buildPlacesXmpInApp1AndVideoAfterJpeg() {
        val jpeg = fakeJpeg()
        val video = fakeMp4(128)
        val result = MotionPhotoWriter.build(jpeg, video, 1500000L)

        // SOI, then APP0, then the XMP APP1.
        assertEquals(0xFF, result[0].toInt() and 0xFF)
        assertEquals(0xD8, result[1].toInt() and 0xFF)
        assertEquals(0xFF, result[2].toInt() and 0xFF)
        assertEquals(0xE0, result[3].toInt() and 0xFF)
        val app1Offset = 4 + (((result[4].toInt() and 0xFF) shl 8) or (result[5].toInt() and 0xFF))
        assertEquals(0xFF, result[app1Offset].toInt() and 0xFF)
        assertEquals(0xE1, result[app1Offset + 1].toInt() and 0xFF)

        val xmpHeader = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
        for (i in xmpHeader.indices) {
            assertEquals(xmpHeader[i], result[app1Offset + 4 + i])
        }

        val videoOffset = result.size - video.size
        assertTrue(MotionPhotoWriter.looksLikeMp4(result, videoOffset))
        assertTrue(MotionPhotoWriter.verifyMotionPhoto(result, video.size.toLong()))
        assertEquals("ftyp", String(result, videoOffset + 4, 4, Charsets.US_ASCII))
    }

    @Test
    fun injectReplacesOldXmpAndKeepsOtherSegments() {
        val oldXmp = MotionPhotoWriter.buildXmp(1L, 1L)
        val jpeg = fakeJpeg()
        val once = MotionPhotoWriter.injectXmp(jpeg, oldXmp)
        val twice = MotionPhotoWriter.injectXmp(once, MotionPhotoWriter.buildXmp(99L, 5L))

        val header = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
        var count = 0
        var index = 0
        while (index + header.size <= twice.size) {
            var match = true
            for (j in header.indices) {
                if (twice[index + j] != header[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                count++
                index += header.size
            } else {
                index++
            }
        }
        assertEquals(1, count)
        assertTrue(String(twice, Charsets.ISO_8859_1).contains("Item:Length=\"99\""))
        assertFalse(String(twice, Charsets.ISO_8859_1).contains("Item:Length=\"1\""))
    }

    @Test
    fun rejectsNonMp4Video() {
        assertFalse(MotionPhotoWriter.looksLikeMp4(ByteArray(20), 0))
        assertFalse(MotionPhotoWriter.verifyMotionPhoto(fakeJpeg(), 10L))
    }

    private fun fakeJpeg(): ByteArray {
        val app0Payload = byteArrayOf(
            'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
            0, 1, 1, 0, 0, 1, 0, 1, 0, 0
        )
        val exifPayload = "Exif\u0000\u0000MM\u0000*".toByteArray(Charsets.ISO_8859_1)
        val sos = byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 8, 1, 1, 0, 0, 0x3F, 0)
        val scan = ByteArray(32) { (it + 1).toByte() }
        val eoi = byteArrayOf(0xFF.toByte(), 0xD9.toByte())

        val out = ByteArrayOutputStreamCompat()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        out.write(byteArrayOf(0xFF.toByte(), 0xE0.toByte()))
        out.writeSegmentLength(app0Payload.size)
        out.write(app0Payload)
        out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte()))
        out.writeSegmentLength(exifPayload.size)
        out.write(exifPayload)
        out.write(sos)
        out.write(scan)
        out.write(eoi)
        return out.toByteArray()
    }

    private fun fakeMp4(payloadSize: Int): ByteArray {
        val total = 8 + payloadSize
        val out = ByteArray(total)
        out[0] = ((total shr 24) and 0xFF).toByte()
        out[1] = ((total shr 16) and 0xFF).toByte()
        out[2] = ((total shr 8) and 0xFF).toByte()
        out[3] = (total and 0xFF).toByte()
        out[4] = 'f'.code.toByte()
        out[5] = 't'.code.toByte()
        out[6] = 'y'.code.toByte()
        out[7] = 'p'.code.toByte()
        for (i in 8 until total) out[i] = (i % 251).toByte()
        return out
    }

    private class ByteArrayOutputStreamCompat {
        private val data = ArrayList<Byte>()
        fun write(bytes: ByteArray) {
            for (b in bytes) data.add(b)
        }

        fun writeSegmentLength(payloadSize: Int) {
            val length = payloadSize + 2
            data.add(((length shr 8) and 0xFF).toByte())
            data.add((length and 0xFF).toByte())
        }

        fun toByteArray(): ByteArray = data.toByteArray()
    }
}
