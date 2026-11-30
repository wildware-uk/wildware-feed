package dev.wildware.agents.app.feed

import android.app.Activity
import android.content.ClipDescription
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.platform.LocalContext
import dev.wildware.agents.Attachable
import dev.wildware.agents.FileSource
import dev.wildware.agents.app.files.DiskFileSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Files or pictures dragged in from another app, side by side on a tablet or a phone in split
 * screen. Plain text dragged in is left to the text box.
 */
actual fun Modifier.fileDropTarget(onHover: (Boolean) -> Unit, onFiles: (List<PendingFile>) -> Unit): Modifier = composed {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hover by rememberUpdatedState(onHover)
    val take by rememberUpdatedState(onFiles)
    val target = remember {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) = hover(true)
            override fun onExited(event: DragAndDropEvent) = hover(false)
            override fun onEnded(event: DragAndDropEvent) = hover(false)
            override fun onDrop(event: DragAndDropEvent): Boolean {
                val drag = event.toAndroidDragEvent()
                // Another app's files are readable only once it says so for this drop.
                context.activity()?.requestDragAndDropPermissions(drag)
                val clip = drag.clipData ?: return false
                val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
                if (uris.isEmpty()) return false
                scope.launch {
                    val files = withContext(Dispatchers.IO) { uris.mapNotNull { readPending(context.contentResolver, it) } }
                    take(files)
                }
                return true
            }
        }
    }
    dragAndDropTarget(
        shouldStartDragAndDrop = { event -> event.mimeTypes().any { !it.startsWith("text/") || it == ClipDescription.MIMETYPE_TEXT_URILIST } },
        target = target,
    )
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/**
 * A shared, picked, dropped or pasted item as a [PendingFile]. A small one is read now (a picture
 * shows its thumbnail); a big one is read as it is copied into the outbox, a piece at a time, so a
 * video of any size goes without filling the memory. Call it off the main thread.
 */
fun readPending(resolver: ContentResolver, uri: Uri): PendingFile? = runCatching {
    var shown: String? = null
    var size: Long? = null
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            shown = cursor.getString(0)
            if (!cursor.isNull(1)) size = cursor.getLong(1)
        }
    }
    // Another app's name and type can be anything: make them ones the dashboard takes.
    val name = Attachable.fileName(shown ?: uri.lastPathSegment, fallback = "shared")
    val type = Attachable.mimeType(resolver.getType(uri), name)
    val known = size?.takeIf { it >= 0 }
        ?: runCatching { resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull()?.takeIf { it >= 0 }
    when {
        known != null && known <= PendingFile.InMemoryBytes -> {
            val bytes = resolver.openInputStream(uri)?.use { readCapped(it, PendingFile.InMemoryBytes + 1) } ?: return null
            PendingFile(name, type, bytes)
        }
        known != null -> PendingFile(name, type, ContentFileSource(resolver, uri, known))
        else -> {
            // An app that won't say how big it is: copy it aside first, then it is a file like any other.
            val copy = File.createTempFile("picked-", null)
            resolver.openInputStream(uri)?.use { input -> copy.outputStream().use { input.copyTo(it) } } ?: return null
            PendingFile(name, type, DiskFileSource(copy))
        }
    }
}.getOrNull()

/**
 * A file another app holds, read a piece at a time: in order (copying it into the outbox), one
 * open stream serves every piece. The permission to read it lasts while the app runs, which is
 * long enough to copy it in.
 */
private class ContentFileSource(private val resolver: ContentResolver, private val uri: Uri, override val size: Long) : FileSource {
    private val lock = Mutex()
    private var stream: InputStream? = null
    private var at = 0L

    override suspend fun read(offset: Long, length: Int): ByteArray = lock.withLock {
        withContext(Dispatchers.IO) {
            var input = stream
            if (input == null || offset != at) {
                input?.close()
                input = resolver.openInputStream(uri) ?: throw IOException("The file is no longer there.")
                var skip = offset
                while (skip > 0) {
                    val n = input.skip(skip)
                    if (n > 0) skip -= n else if (input.read() >= 0) skip -= 1 else break
                }
                stream = input
                at = offset
            }
            val out = ByteArray(length)
            var done = 0
            while (done < length) {
                val n = input.read(out, done, length - done)
                if (n < 0) break
                done += n
            }
            at += done
            if (done < length || at >= size) {
                input.close()
                stream = null
            }
            if (done == length) out else out.copyOf(done)
        }
    }
}

/** At most [limit] bytes from [input]. */
fun readCapped(input: InputStream, limit: Long): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (total < limit) {
        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - total).toInt())
        if (n < 0) break
        out.write(buffer, 0, n)
        total += n
    }
    return out.toByteArray()
}

/** A hardware keyboard's Ctrl+V reaches the text box's own paste, which [PastesFiles] hooks. */
actual fun clipboardFiles(): List<PendingFile>? = null

/**
 * Compose's content receiver on the text box: the long-press Paste, Ctrl+V and the keyboard's
 * clipboard and image suggestions all hand it what they carry. Each item that is a file (a picture
 * copied from Photos, Chrome or a screenshot) is taken and read off the main thread; text goes on
 * into the box as before. With the receiver on, Paste shows for a clipboard holding only a picture.
 * Android tells the owner when an app reads the clipboard; this reads it only on their paste.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
actual fun PastesFiles(enabled: Boolean, onFiles: (List<PendingFile>) -> Unit, content: @Composable (Modifier) -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val take by rememberUpdatedState(onFiles)
    val receiver = remember(resolver, scope) {
        Modifier.contentReceiver { pasted ->
            val uris = mutableListOf<Uri>()
            val rest = pasted.consume { item ->
                val uri = item.uri
                val file = uri != null && Pasted.takesItem(hasText = item.text != null, scheme = uri.scheme)
                if (file) uris += uri
                file
            }
            if (uris.isNotEmpty()) scope.launch {
                val files = withContext(Dispatchers.IO) { uris.mapNotNull { readPending(resolver, it) } }
                take(files)
            }
            rest
        }
    }
    content(if (enabled) receiver else Modifier)
}
