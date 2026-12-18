package com.hamoudi.livephoto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MotionPhotoIntegrationTest {

    @Test
    fun buildsValidMotionPhotoFromRealJpegAndMp4() {
        val jpeg = javaClass.getResourceAsStream("/sample.jpg")!!.use { it.readBytes() }
        val video = javaClass.getResourceAsStream("/sample.mp4")!!.use { it.readBytes() }

        val result = MotionPhotoWriter.build(jpeg, video, 500_000L)

        assertTrue(MotionPhotoWriter.verifyMotionPhoto(result, video.size.toLong()))
        assertTrue(MotionPhotoWriter.looksLikeMp4(result, result.size - video.size))

        val outFile = File("build/tmp/motion-photo-test/out.jpg")
        outFile.parentFile?.mkdirs()
        outFile.writeBytes(result)

        // The JPEG part must remain readable even with the MP4 appended.
        val jpegPart = result.copyOfRange(0, result.size - video.size)
        assertEquals(0xFF, jpegPart[0].toInt() and 0xFF)
        assertEquals(0xD8, jpegPart[1].toInt() and 0xFF)
        assertEquals(0xFF, jpegPart[jpegPart.size - 2].toInt() and 0xFF)
        assertEquals(0xD9, jpegPart[jpegPart.size - 1].toInt() and 0xFF)
        // The extracted video bytes must match the original MP4.
        val extracted = result.copyOfRange(result.size - video.size, result.size)
        assertTrue(extracted.contentEquals(video))
    }
}
