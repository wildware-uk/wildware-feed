package dev.wildware.agents.app.feed

import coil3.ComponentRegistry
import coil3.request.ImageRequest

/**
 * A decoded picture that moves. Whoever shows it calls [play] while it is on screen and cancels
 * that call when it leaves, which is what stops it: nothing here runs on its own.
 */
interface PlayableImage {
    /** Steps through the frames, forever, until cancelled. */
    suspend fun play()
}

/** Teaches the image loader to decode animated GIFs and WebPs: Coil's own on Android, Skia's elsewhere. */
internal expect fun ComponentRegistry.Builder.addAnimatedImageDecoders()

/** Makes this request decode the first frame only, as a plain picture. */
internal expect fun ImageRequest.Builder.stillOnly()
