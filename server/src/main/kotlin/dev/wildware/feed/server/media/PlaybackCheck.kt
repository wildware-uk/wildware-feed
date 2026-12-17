package dev.wildware.feed.server.media

/**
 * Whether a video's encoding plays everywhere (migration 092). Windows Media Foundation and iPhones
 * decode only 8-bit 4:2:0 H.264: 4:4:4, 4:2:2 and 10-bit files show "can't be decoded". The server
 * never transcodes, so it says so in plain words and tells the fix; the uploading agent re-encodes.
 */
object PlaybackCheck {
    private val PLAIN = setOf("yuv420p", "yuvj420p")
    private val NAMES = mapOf("h264" to "H.264", "hevc" to "HEVC", "av1" to "AV1", "vp9" to "VP9")

    const val FIX = "Re-encode with: ffmpeg -i in.mp4 -c:v libx264 -pix_fmt yuv420p -crf 20 -movflags +faststart out.mp4, then upload again."

    /** A plain warning with the fix, or null when the video plays everywhere or can't be judged. */
    fun warning(videoCodec: String?, pixFmt: String?, profile: String? = null): String? {
        val codec = videoCodec?.lowercase() ?: return null
        val name = NAMES[codec] ?: return null
        val format = pixFmt?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (format in PLAIN) return null
        val what = listOfNotNull(describe(format), profile?.takeIf { it.isNotBlank() }).let { if (it.isEmpty()) "" else " ${it.joinToString(", ")}" }
        return "This video is $name$what ($format): Windows and iPhones can't play it. $FIX"
    }

    /** `4:4:4`, `4:2:2` or `10-bit`, from the pixel format name; null when it says neither. */
    private fun describe(format: String): String? {
        val bits = Regex("(?<=\\D)(9|10|12|14|16)(?=le|be|$)").find(format)?.value
        val chroma = when {
            format.startsWith("yuv444") || format.startsWith("yuva444") || format.startsWith("gbr") -> "4:4:4"
            format.startsWith("yuv422") || format.startsWith("yuva422") -> "4:2:2"
            format.startsWith("yuv411") -> "4:1:1"
            format.startsWith("yuv440") -> "4:4:0"
            else -> null
        }
        return listOfNotNull(chroma, bits?.let { "$it-bit" }).joinToString(" ").ifEmpty { null }
    }
}
