package dev.wildware.agents.app.model3d

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

actual fun PixelImage(width: Int, height: Int): PixelImage = SkiaPixelImage(width, height)

private class SkiaPixelImage(override val width: Int, override val height: Int) : PixelImage {
    private val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
    private val bitmap = Bitmap().apply { allocPixels(info) }
    private val bytes = ByteArray(width * height * 4)

    // Compose makes a fresh Skia image from the bitmap each time it draws, so new pixels show.
    override val image: ImageBitmap = bitmap.asComposeImageBitmap()

    override fun set(argb: IntArray) {
        // An ARGB int laid out little-endian is B, G, R, A: Skia's BGRA_8888.
        val b = bytes
        var o = 0
        for (i in 0 until width * height) {
            val p = argb[i]
            b[o] = p.toByte()
            b[o + 1] = (p shr 8).toByte()
            b[o + 2] = (p shr 16).toByte()
            b[o + 3] = (p ushr 24).toByte()
            o += 4
        }
        bitmap.installPixels(info, b, width * 4)
        bitmap.notifyPixelsChanged()
    }
}
