package dev.wildware.agents.app.feed

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.wildware.agents.Attachable
import dev.wildware.agents.BytesSource
import dev.wildware.agents.DirectUpload
import dev.wildware.agents.FileSource
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.Icons
import dev.wildware.agents.app.design.pressable
import kotlin.math.roundToInt

/**
 * A file the owner picked, dropped or pasted, waiting to go up with a message. A small one is held
 * in memory; a big one is read from where it is, a piece at a time, so a file of any size can go.
 */
class PendingFile(val name: String, val mimeType: String, val source: FileSource) {
    constructor(name: String, mimeType: String, bytes: ByteArray) : this(name, mimeType, BytesSource(bytes))

    /** The whole file when it is held in memory, for a picture's thumbnail; null for a big one. */
    val bytes: ByteArray? get() = (source as? BytesSource)?.bytes

    val size: Long get() = source.size

    val isImage: Boolean get() = mimeType.startsWith("image/")

    companion object {
        /** Files up to this are read into memory when picked; bigger ones are read as they go up. */
        const val InMemoryBytes: Long = DirectUpload.ThresholdBytes
    }
}

/**
 * Picks files to attach: a file dialog on desktop; on a phone, the photo picker here and its
 * file browser in [LocalDocumentPicker] (both handed in from Swift or Android). It calls
 * [onPicked] once, with nothing if the owner cancels.
 */
fun interface FilePicker {
    fun pick(onPicked: (List<PendingFile>) -> Unit)
}

val LocalFilePicker = staticCompositionLocalOf<FilePicker?> { null }

/**
 * A phone's file browser (Files on iPhone, the documents picker on Android), for any file, beside
 * its photo picker in [LocalFilePicker]. Null where the one picker takes any file already (desktop).
 */
val LocalDocumentPicker = staticCompositionLocalOf<FilePicker?> { null }

/**
 * The rules for a photo taken with the camera, shared by both phones. The iPhone's `CameraPicker`
 * (iosApp/App/PhotoPicker.swift) repeats these numbers as constants: keep the two in step.
 * A taken photo is always redrawn: its orientation is baked into the pixels (cameras only set a
 * flag, which not every viewer reads) and its metadata, GPS included, is left behind.
 */
object CameraPhoto {
    /** The longest side, in pixels, a taken photo is sent at. */
    const val MaxLongSide = 4096

    /** JPEG quality, out of 100. */
    const val JpegQuality = 85

    /** A photo over this many bytes is made smaller until it fits. */
    const val MaxBytes = 10 * 1024 * 1024

    /** [width] by [height] scaled down to fit [maxLongSide] on its longer side; never scaled up. */
    fun fit(width: Int, height: Int, maxLongSide: Int = MaxLongSide): Pair<Int, Int> {
        val longSide = maxOf(width, height)
        if (longSide <= maxLongSide || longSide <= 0) return width to height
        val scale = maxLongSide.toDouble() / longSide
        return maxOf(1, (width * scale).roundToInt()) to maxOf(1, (height * scale).roundToInt())
    }

    /** The biggest power of two to decode a picture smaller by, and still have [maxLongSide] pixels left on its longer side. */
    fun sampleSize(width: Int, height: Int, maxLongSide: Int = MaxLongSide): Int {
        val longSide = maxOf(width, height)
        var sample = 1
        while (longSide / (sample * 2) >= maxLongSide) sample *= 2
        return sample
    }
}

/**
 * A phone's camera, for one still photo: "Take photo" in the paperclip. Null where there is no
 * camera to offer (desktop, web, the iPhone simulator). It calls [FilePicker.pick]'s [onPicked]
 * once, with nothing if the owner cancels.
 */
val LocalCameraPicker = staticCompositionLocalOf<FilePicker?> { null }

/** Takes dropped files: on desktop, from the file manager. Elsewhere it does nothing. */
expect fun Modifier.fileDropTarget(onHover: (Boolean) -> Unit, onFiles: (List<PendingFile>) -> Unit): Modifier

/**
 * Files or a picture on the clipboard, for a keyboard paste (Cmd+V or Ctrl+V); null when it only
 * holds text. Read only when the owner pastes, never before.
 */
expect fun clipboardFiles(): List<PendingFile>?

/**
 * Lets the phone's own Paste put pictures and files from the clipboard into the message box, as
 * the paperclip would; text still pastes as text. [content] is the text box, given the modifier
 * to wear. On Android that takes them from the long-press Paste and from the keyboard (its
 * clipboard and image suggestions); on iPhone, the long-press Paste shows whenever the clipboard
 * holds a picture. Elsewhere it changes nothing: desktop and web paste through [clipboardFiles].
 * Off ([enabled] false), the box pastes only text.
 */
@Composable
expect fun PastesFiles(enabled: Boolean, onFiles: (List<PendingFile>) -> Unit, content: @Composable (Modifier) -> Unit)

/** What a pasted clipboard item goes up as, for the phones. */
object Pasted {
    /** A picture's type as the dashboard takes it, and the extension its name ends in. */
    data class ImageType(val mimeType: String, val extension: String)

    val Png = ImageType("image/png", "png")
    val Jpeg = ImageType("image/jpeg", "jpg")

    /** iPhone's names for the picture types sent as they are, best first. */
    private val kept = listOf(
        "public.png" to Png,
        "public.jpeg" to Jpeg,
        "com.compuserve.gif" to ImageType("image/gif", "gif"),
        "org.webmproject.webp" to ImageType("image/webp", "webp"),
    )

    /** iPhone's names for pictures the dashboard doesn't show (HEIC, TIFF, BMP), sent as JPEG instead. */
    private val converted = setOf("public.heic", "public.heif", "public.tiff", "com.microsoft.bmp", "public.image")

    /** Of the types an iPhone clipboard item comes in, the one to send as it is, with its type; null when none is. */
    fun keptImage(types: Collection<String>): Pair<String, ImageType>? = kept.firstOrNull { it.first in types }

    /** Of the types an iPhone clipboard item comes in, a picture to turn into a JPEG; null when it holds none. */
    fun convertedImage(types: Collection<String>): String? = types.firstOrNull { it in converted }

    /** The name the picture at [index] of a paste goes up as: pasted-image.png, then pasted-image-2.png and on. */
    fun imageName(index: Int, type: ImageType): String =
        if (index == 0) "pasted-image.${type.extension}" else "pasted-image-${index + 1}.${type.extension}"

    /**
     * Whether an Android clipboard item is a file to attach: one with an address another app lets
     * this one read ([scheme] "content") and no text. Text, links and anything with words paste as text.
     */
    fun takesItem(hasText: Boolean, scheme: String?): Boolean = !hasText && scheme == "content"
}

/** The type of a file from its name, for what the clipboard and drops don't say. */
fun mimeTypeOf(name: String): String = Attachable.typeOf(name)

/** The files waiting in the composer: a thumbnail for pictures, a chip for the rest, each with a remove button. */
@Composable
fun AttachmentStrip(files: List<PendingFile>, onRemove: (PendingFile) -> Unit, modifier: Modifier = Modifier) {
    if (files.isEmpty()) return
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.medium
    Row(
        modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        files.forEach { file ->
            Box(Modifier.semantics(mergeDescendants = false) { contentDescription = "Attached: ${file.name}" }) {
                val picture = file.bytes?.takeIf { file.isImage }
                if (picture != null) {
                    AsyncImage(
                        model = picture,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(64.dp).clip(shape).border(1.dp, colors.border, shape),
                    )
                } else {
                    Column(
                        Modifier.width(120.dp).clip(shape).background(colors.surfaceSunken).border(1.dp, colors.border, shape).padding(10.dp),
                    ) {
                        Icon(Icons.Paperclip, null, tint = colors.textMuted, modifier = Modifier.size(16.dp))
                        MetaText(file.name, Modifier.padding(top = 4.dp).clearAndSetSemantics { }, color = colors.text)
                    }
                }
                Box(
                    Modifier.align(Alignment.TopEnd).padding(2.dp).clip(CircleShape).pressable("Remove ${file.name}", CircleShape) { onRemove(file) },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(20.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.Close, null, tint = Color.White, modifier = Modifier.size(12.dp))
                    }
                }
            }
        }
    }
}

/** Why [file] can't go with a message (it is empty), or null when it can. */
internal fun refusalOf(file: PendingFile): String? = Attachable.refusal(file.name, file.mimeType, file.size)

