package dev.wildware.agents.app.feed

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIPasteboard
import platform.posix.memcpy

/** iPhone has no file drop onto an app's box; the photo picker is the way in. */
actual fun Modifier.fileDropTarget(onHover: (Boolean) -> Unit, onFiles: (List<PendingFile>) -> Unit): Modifier = this

/** A hardware keyboard's Cmd+V (on an iPad, or a keyboard paired with a phone) pastes pictures too. */
actual fun clipboardFiles(): List<PendingFile>? = pasteboardImages().takeIf { it.isNotEmpty() }

/**
 * The text box's long-press menu, with iPhone's own Paste attaching the clipboard's pictures. Compose
 * offers Paste only for text, so the menu goes through [PicturePasteToolbar]: while the clipboard
 * says it holds a picture (asking that doesn't read it, so iPhone shows no "pasted from" note), Paste
 * shows and attaches it. Text alone pastes as before.
 */
@Composable
actual fun PastesFiles(enabled: Boolean, onFiles: (List<PendingFile>) -> Unit, content: @Composable (Modifier) -> Unit) {
    val base = LocalTextToolbar.current
    // Always in place, so turning it off (to edit a sent message) doesn't rebuild the box and lose the cursor.
    val on by rememberUpdatedState(enabled)
    val take by rememberUpdatedState(onFiles)
    val toolbar = remember(base) { PicturePasteToolbar(base, enabled = { on }) { take(it) } }
    CompositionLocalProvider(LocalTextToolbar provides toolbar) { content(Modifier) }
}

/** [base], with its Paste attaching pictures when the clipboard holds any and it is [enabled]. */
private class PicturePasteToolbar(
    private val base: TextToolbar,
    private val enabled: () -> Boolean,
    private val onFiles: (List<PendingFile>) -> Unit,
) : TextToolbar {
    override val status: TextToolbarStatus get() = base.status

    override fun hide() = base.hide()

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
    ) = base.showMenu(rect, onCopyRequested, paste(onPasteRequested), onCutRequested, onSelectAllRequested)

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
        onAutofillRequested: (() -> Unit)?,
    ) = base.showMenu(rect, onCopyRequested, paste(onPasteRequested), onCutRequested, onSelectAllRequested, onAutofillRequested)

    /**
     * Paste for the menu: with a picture on the clipboard, it attaches the pictures (as Messages
     * does, a link copied with a picture is left out); without one, the text box's own. The
     * clipboard is read only here, when the owner taps Paste.
     */
    private fun paste(text: (() -> Unit)?): (() -> Unit)? {
        if (!enabled() || !UIPasteboard.generalPasteboard.hasImages) return text
        return {
            val files = pasteboardImages()
            if (files.isEmpty()) text?.invoke() else onFiles(files)
        }
    }
}

/**
 * The pictures on the clipboard, one per item: PNG, JPEG, GIF or WebP as they were copied; HEIC
 * and other kinds the dashboard doesn't show, as JPEG. Empty when it holds none.
 */
private fun pasteboardImages(): List<PendingFile> {
    val board = UIPasteboard.generalPasteboard
    if (!board.hasImages) return emptyList()
    val images = board.items.mapNotNull { item -> (item as? Map<*, *>)?.let(::imageOf) }
    return images.mapIndexed { i, (type, bytes) -> PendingFile(Pasted.imageName(i, type), type.mimeType, bytes) }
}

/** The picture in one clipboard item, keyed by its kinds, or null when it holds none. */
private fun imageOf(item: Map<*, *>): Pair<Pasted.ImageType, ByteArray>? {
    val types = item.keys.filterIsInstance<String>()
    Pasted.keptImage(types)?.let { (kind, type) ->
        when (val value = item[kind]) {
            is NSData -> return type to value.toByteArray()
            is UIImage -> UIImagePNGRepresentation(value)?.let { return Pasted.Png to it.toByteArray() }
        }
    }
    val kind = Pasted.convertedImage(types) ?: return null
    val image = when (val value = item[kind]) {
        is UIImage -> value
        is NSData -> UIImage.imageWithData(value)
        else -> null
    } ?: return null
    return UIImageJPEGRepresentation(image, 0.9)?.let { Pasted.Jpeg to it.toByteArray() }
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    val bytes = ByteArray(length.toInt())
    if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), this.bytes, length) }
    return bytes
}
