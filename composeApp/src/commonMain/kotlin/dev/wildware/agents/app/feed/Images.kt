package dev.wildware.agents.app.feed

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.disk.DiskCache
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.ImageRequest
import coil3.request.crossfade
import dev.wildware.agents.app.design.AgentTheme
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.http.encodeURLPathPart
import okio.Path.Companion.toPath

/** Where the dashboard is and the key its media wants. Images elsewhere get no key. */
@Immutable
data class MediaAuth(val serverUrl: String, val authorization: String?)

val LocalMediaAuth = staticCompositionLocalOf<MediaAuth?> { null }

/**
 * Builds the app's image loader: fetched with the app's own network engine, kept in memory and in
 * a disk cache when [cacheDir] is given, so pictures show at once next time and offline.
 */
fun agentsImageLoader(context: PlatformContext, engine: () -> HttpClientEngine, cacheDir: String?): ImageLoader =
    ImageLoader.Builder(context)
        .components {
            add(KtorNetworkFetcherFactory(httpClient = { HttpClient(engine()) }))
            addAnimatedImageDecoders()
        }
        .apply {
            if (cacheDir != null) {
                diskCache { DiskCache.Builder().directory(cacheDir.toPath()).maxSizeBytes(256L * 1024 * 1024).build() }
            }
        }
        .crossfade(true)
        .build()

/**
 * An attached picture. A real one loads from [Attachment.url] with the device key; previews and
 * screenshots, which have no url, paint the stand-in scene instead. The alt text belongs to the
 * caller, which knows what the picture is for.
 */
@Composable
fun AttachmentImage(
    attachment: Attachment,
    modifier: Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    /** Told the loaded picture's size in pixels, for the viewer when the dashboard didn't measure it. */
    onLoaded: ((androidx.compose.ui.geometry.Size) -> Unit)? = null,
    /** Lets a GIF play. Off for small tiles, which stay still. */
    animate: Boolean = true,
) {
    // Removed by the owner's media retention: say so where it was, and never ask for it.
    attachment.removedAfterDays?.let { days ->
        RemovedMediaTile(days, modifier)
        return
    }
    // Still being made, or never will be: say which where it will be, and ask for nothing.
    attachment.notReady?.let { why ->
        val upload by rememberUpload(attachment.uploadId)
        upload?.let { UploadTile(it, modifier) } ?: NotReadyMediaTile(why, modifier)
        return
    }
    val url = attachment.url
    if (url == null) {
        SceneArt(attachment.scene, modifier)
        return
    }
    val auth = LocalMediaAuth.current
    val context = LocalPlatformContext.current
    val request = remember(url, auth, animate) {
        ImageRequest.Builder(context)
            .data(url)
            .apply {
                // A still tile gets the plain decoder, and its own memory-cache entry, so it never
                // hands the viewer a still picture of a GIF.
                if (!animate) stillOnly()
                val key = auth?.authorization
                if (key != null && url.startsWith(auth.serverUrl)) {
                    httpHeaders(NetworkHeaders.Builder().set("Authorization", key).build())
                }
            }
            .build()
    }
    var moving by remember(request) { mutableStateOf<PlayableImage?>(null) }
    // Plays while this is on screen: leaving composition cancels it, so a GIF scrolled away stops.
    moving?.let { image -> LaunchedEffect(image) { image.play() } }
    AsyncImage(
        model = request,
        contentDescription = null,
        modifier = modifier,
        contentScale = contentScale,
        placeholder = ColorPainter(AgentTheme.colors.surfaceSunken),
        error = ColorPainter(AgentTheme.colors.surfaceSunken),
        onSuccess = { state ->
            if (animate) moving = state.result.image as? PlayableImage
            onLoaded?.invoke(state.painter.intrinsicSize)
        },
    )
}

/**
 * A picture in a small tile, beside others: it stays still, and a GIF shows from its still copy
 * rather than downloading itself. It plays where it is opened.
 */
@Composable
fun StillPicture(attachment: Attachment, modifier: Modifier, contentScale: ContentScale = ContentScale.Crop) {
    val still = remember(attachment) { attachment.still() }
    AttachmentImage(still, modifier, contentScale, animate = false)
}

/** Where a member's picture is: the dashboard's small square of it. */
fun avatarUrl(serverUrl: String, mediaId: String): String =
    serverUrl.trimEnd('/') + "/media/${mediaId.encodeURLPathPart()}/avatar"

/** What tests find a member's picture by. */
const val AvatarPictureTag = "avatar-picture"

/**
 * A member's picture, from the dashboard with the device key, filling its badge. Nothing shows
 * while it loads or if it can't: the letter under it stays.
 */
@Composable
internal fun AvatarPicture(mediaId: String, auth: MediaAuth, modifier: Modifier) {
    val context = LocalPlatformContext.current
    val request = remember(mediaId, auth) {
        ImageRequest.Builder(context)
            .data(avatarUrl(auth.serverUrl, mediaId))
            .apply { auth.authorization?.let { httpHeaders(NetworkHeaders.Builder().set("Authorization", it).build()) } }
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        modifier = modifier,
        contentScale = ContentScale.Crop,
    )
}
