package dev.wildware.agents.app.feed

import android.os.Build
import coil3.ComponentRegistry
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder

/** The platform's animated decoder from Android 9; Coil's own GIF decoder before that. Their drawables start and stop with the composable. */
internal actual fun ComponentRegistry.Builder.addAnimatedImageDecoders() {
    if (Build.VERSION.SDK_INT >= 28) add(AnimatedImageDecoder.Factory()) else add(GifDecoder.Factory())
}
