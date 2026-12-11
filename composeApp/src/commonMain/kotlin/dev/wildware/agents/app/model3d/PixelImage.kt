package dev.wildware.agents.app.model3d

import androidx.compose.ui.graphics.ImageBitmap

/**
 * A picture the renderer's pixels are copied into, kept and reused frame after frame, and drawn
 * by Compose as [image]. Fill it off the main thread while it is not on screen.
 */
interface PixelImage {
    val width: Int
    val height: Int
    val image: ImageBitmap

    /** Copies [argb] (row by row, at least width * height of them) into the picture. */
    fun set(argb: IntArray)
}

expect fun PixelImage(width: Int, height: Int): PixelImage
