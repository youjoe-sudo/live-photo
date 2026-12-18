package com.hamoudi.livephoto

import java.io.ByteArrayOutputStream

/**
 * Builds a Google Motion Photo JPEG: a JPEG still with an XMP APP1 segment,
 * followed by the MP4 video bytes with no separator.
 */
object MotionPhotoWriter {

    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
    private const val MOTION_PHOTO_FLAG = "GCamera:MotionPhoto=\"1\""
    private const val XMP_SEARCH_LIMIT = 256 * 1024

    fun buildXmp(videoLength: Long, presentationUs: Long): String = """
<?xpacket begin="\uFEFF" id="W5M0MpCehiHzreSzNTczkc9d"?>
<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="LivePhoto/1.0">
 <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
  <rdf:Description rdf:about=""
    xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
    xmlns:Container="http://ns.google.com/photos/1.0/container/"
    xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
    GCamera:MotionPhoto="1"
    GCamera:MotionPhotoVersion="1"
    GCamera:MotionPhotoPresentationTimestampUs="$presentationUs"
    GCamera:MicroVideo="1"
    GCamera:MicroVideoVersion="1"
    GCamera:MicroVideoOffset="$videoLength"
    GCamera:MicroVideoPresentationTimestampUs="$presentationUs">
   <Container:Directory>
    <rdf:Seq>
     <rdf:li rdf:parseType="Resource">
      <Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary" Item:Length="0"/>
     </rdf:li>
     <rdf:li rdf:parseType="Resource">
      <Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="$videoLength"/>
     </rdf:li>
    </rdf:Seq>
   </Container:Directory>
  </rdf:Description>
 </rdf:RDF>
</x:xmpmeta>
<?xpacket end="w"?>
""".trimIndent()

    fun injectXmp(jpeg: ByteArray, xmp: String): ByteArray {
        val clean = normalizeJpeg(jpeg)
        val payload = XMP_HEADER + xmp.toByteArray(Charsets.UTF_8)
        val segLen = payload.size + 2
        require(segLen <= 0xFFFF) { "XMP is too large for one APP1 segment" }

        val app1 = ByteArray(2 + segLen)
        app1[0] = 0xFF.toByte()
        app1[1] = 0xE1.toByte()
        app1[2] = ((segLen shr 8) and 0xFF).toByte()
        app1[3] = (segLen and 0xFF).toByte()
        payload.copyInto(app1, 4)

        val out = ByteArrayOutputStream(clean.size + app1.size)
        out.write(0xFF)
        out.write(0xD8)

        var pos = 2
        // Keep JFIF APP0 first when it is directly after SOI.
        if (pos + 4 <= clean.size &&
            clean[pos] == 0xFF.toByte() &&
            clean[pos + 1] == 0xE0.toByte()
        ) {
            val len = ((clean[pos + 2].toInt() and 0xFF) shl 8) or
                (clean[pos + 3].toInt() and 0xFF)
            val total = 2 + len
            if (len >= 2 && pos + total <= clean.size) {
                out.write(clean, pos, total)
                pos += total
            }
        }

        out.write(app1)

        while (pos < clean.size) {
            if (pos + 4 <= clean.size && clean[pos] == 0xFF.toByte()) {
                val marker = clean[pos + 1].toInt() and 0xFF
                if (marker == 0xDA || marker == 0xD9) {
                    out.write(clean, pos, clean.size - pos)
                    break
                }
                if (marker == 0x01 || marker in 0xD0..0xD7) {
                    out.write(clean, pos, 2)
                    pos += 2
                    continue
                }
                val len = ((clean[pos + 2].toInt() and 0xFF) shl 8) or
                    (clean[pos + 3].toInt() and 0xFF)
                val total = 2 + len
                if (len >= 2 && pos + total <= clean.size) {
                    if (marker == 0xE1 && isXmpSegment(clean, pos + 4, len - 2)) {
                        pos += total
                        continue
                    }
                    out.write(clean, pos, total)
                    pos += total
                    continue
                }
            }
            out.write(clean, pos, clean.size - pos)
            break
        }
        return out.toByteArray()
    }

    fun mux(stillWithXmp: ByteArray, video: ByteArray): ByteArray = stillWithXmp + video

    fun looksLikeMp4(b: ByteArray, offset: Int): Boolean {
        if (offset < 0 || offset + 8 > b.size) return false
        val boxSize = ((b[offset].toLong() and 0xFF) shl 24) or
            ((b[offset + 1].toLong() and 0xFF) shl 16) or
            ((b[offset + 2].toLong() and 0xFF) shl 8) or
            (b[offset + 3].toLong() and 0xFF)
        val type = String(b, offset + 4, 4, Charsets.US_ASCII)
        return boxSize >= 8 && boxSize <= (b.size - offset).toLong() && type == "ftyp"
    }

    fun build(stillJpeg: ByteArray, video: ByteArray, presentationUs: Long): ByteArray {
        require(video.isNotEmpty()) { "Video is empty" }
        require(looksLikeMp4(video, 0)) { "Video is not a valid MP4" }
        val cleanJpeg = normalizeJpeg(stillJpeg)
        val xmp = buildXmp(video.size.toLong(), presentationUs.coerceAtLeast(-1L))
        val withXmp = injectXmp(cleanJpeg, xmp)
        val result = mux(withXmp, video)
        require(verifyMotionPhoto(result, video.size.toLong())) {
            "Motion Photo verification failed"
        }
        return result
    }

    fun verifyMotionPhoto(bytes: ByteArray, videoLength: Long): Boolean {
        if (videoLength <= 0L || videoLength > bytes.size.toLong()) return false
        val offsetLong = bytes.size.toLong() - videoLength
        if (offsetLong <= 0L || offsetLong > Int.MAX_VALUE) return false
        return looksLikeMp4(bytes, offsetLong.toInt()) && hasMotionXmp(bytes)
    }

    private fun normalizeJpeg(jpeg: ByteArray): ByteArray {
        require(jpeg.size >= 4 &&
            jpeg[0] == 0xFF.toByte() &&
            jpeg[1] == 0xD8.toByte()
        ) { "Not a JPEG" }

        // Drop any trailing bytes after the final EOI so the MP4 starts cleanly.
        var end = jpeg.size
        var i = jpeg.size - 2
        while (i >= 2) {
            if (jpeg[i] == 0xFF.toByte() && jpeg[i + 1] == 0xD9.toByte()) {
                end = i + 2
                break
            }
            i--
        }
        require(end >= 4) { "JPEG has no EOI marker" }
        return if (end == jpeg.size) jpeg else jpeg.copyOf(end)
    }

    private fun isXmpSegment(data: ByteArray, offset: Int, length: Int): Boolean {
        if (length < XMP_HEADER.size || offset + XMP_HEADER.size > data.size) return false
        for (i in XMP_HEADER.indices) {
            if (data[offset + i] != XMP_HEADER[i]) return false
        }
        return true
    }

    private fun hasMotionXmp(bytes: ByteArray): Boolean {
        val limit = minOf(bytes.size, XMP_SEARCH_LIMIT)
        return containsAscii(bytes, XMP_HEADER, limit) && containsAscii(
            bytes,
            MOTION_PHOTO_FLAG.toByteArray(Charsets.US_ASCII),
            limit
        )
    }

    private fun containsAscii(haystack: ByteArray, needle: ByteArray, limit: Int): Boolean {
        if (needle.isEmpty() || needle.size > limit) return false
        val last = limit - needle.size
        outer@ for (i in 0..last) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }
}
