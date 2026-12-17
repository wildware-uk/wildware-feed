package dev.wildware.feed.server.media

/**
 * Whether a video's encoding plays everywhere (migration 092). The Windows app and iPhones decode
 * only 8-bit 4:2:0 H.264: 4:4:4, 4:2:2 and 10-bit H.264 show "can't be decoded". HEVC, AV1 and VP9 are
 * flagged only when the chroma isn't 4:2:0 (iPhones play 10-bit 4:2:0 HEVC). The server never
 * transcodes, so it says so in plain words and tells the fix; the uploading agent re-encodes.
 */
object PlaybackCheck {
    private val PLAIN = setOf("yuv420p", "yuvj420p")
    private val NAMES = mapOf("h264" to "H.264", "hevc" to "HEVC", "av1" to "AV1", "vp9" to "VP9")

    /** yuv420p needs even sizes, so the fix rounds them down. */
    const val FIX = "Re-encode with: ffmpeg -i in.mp4 -c:v libx264 -pix_fmt yuv420p -vf \"scale=trunc(iw/2)*2:trunc(ih/2)*2\" -crf 20 -movflags +faststart out.mp4, then upload it again."

    /** A plain warning with the fix, or null when the video plays everywhere or can't be judged. */
    fun warning(videoCodec: String?, pixFmt: String?, profile: String? = null): String? {
        val codec = videoCodec?.lowercase() ?: return null
        val name = NAMES[codec] ?: return null
        val format = pixFmt?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (format in PLAIN) return null
        // Past H.264, only a chroma other than 4:2:0 is a problem: 10-bit 4:2:0 plays on iPhones.
        if (codec != "h264" && (format.startsWith("yuv420") || format.startsWith("yuvj420") || chroma(format) == null)) return null
        val what = listOfNotNull(describe(format), profile?.takeIf { it.isNotBlank() }).let { if (it.isEmpty()) "" else " ${it.joinToString(", ")}" }
        return "This video is $name$what ($format). It won't play in the Windows app or on iPhone. $FIX"
    }

    private fun chroma(format: String): String? = when {
        format.startsWith("yuv444") || format.startsWith("yuva444") || format.startsWith("yuvj444") || format.startsWith("gbr") -> "4:4:4"
        format.startsWith("yuv422") || format.startsWith("yuva422") || format.startsWith("yuvj422") -> "4:2:2"
        format.startsWith("yuv411") -> "4:1:1"
        format.startsWith("yuv440") || format.startsWith("yuvj440") -> "4:4:0"
        else -> null
    }

    /** `4:4:4`, `4:2:2` or `10-bit`, from the pixel format name; null when it says neither. */
    private fun describe(format: String): String? {
        val bits = Regex("(?<=\\D)(9|10|12|14|16)(?=le|be|$)").find(format)?.value
        return listOfNotNull(chroma(format), bits?.let { "$it-bit" }).joinToString(" ").ifEmpty { null }
    }
}
