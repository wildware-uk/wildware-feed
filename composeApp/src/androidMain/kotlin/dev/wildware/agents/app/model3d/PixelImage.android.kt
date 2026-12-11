package dev.wildware.agents.app.model3d

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

actual fun PixelImage(width: Int, height: Int): PixelImage = AndroidPixelImage(width, height)

private class AndroidPixelImage(override val width: Int, override val height: Int) : PixelImage {
    private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    override val image: ImageBitmap = bitmap.asImageBitmap()

    override fun set(argb: IntArray) {
        bitmap.setPixels(argb, 0, width, 0, 0, width, height)
    }
}
