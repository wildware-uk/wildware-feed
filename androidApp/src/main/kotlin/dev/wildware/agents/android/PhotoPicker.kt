package dev.wildware.agents.android

import android.content.ContentResolver
import android.net.Uri
import dev.wildware.agents.app.feed.FilePicker
import dev.wildware.agents.app.feed.PendingFile
import dev.wildware.agents.app.feed.readPending
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The composer's paperclip: Android's own photo picker, which needs no permission and shows only
 * what the owner picks. Each item is read off the main thread.
 */
class AndroidPhotoPicker(
    hooks: ActivityHooks,
    resolver: ContentResolver,
    scope: CoroutineScope,
) : FilePicker by UriPicker({ hooks.pickMedia }, resolver, scope)

/**
 * The paperclip's "Files": Android's documents picker, for any file from any app or drive. Like
 * the photo picker it needs no permission; the owner's pick is the permission.
 */
class AndroidDocumentPicker(
    hooks: ActivityHooks,
    resolver: ContentResolver,
    scope: CoroutineScope,
) : FilePicker by UriPicker({ hooks.pickDocuments }, resolver, scope)

/** Opens what [opener] gives (while an activity is on screen) and reads each picked item. */
private class UriPicker(
    private val opener: () -> ((onPicked: (List<Uri>) -> Unit) -> Unit)?,
    private val resolver: ContentResolver,
    private val scope: CoroutineScope,
) : FilePicker {
    override fun pick(onPicked: (List<PendingFile>) -> Unit) {
        val open = opener() ?: return onPicked(emptyList())
        open { uris ->
            scope.launch {
                val files = withContext(Dispatchers.IO) { uris.mapNotNull { readPending(resolver, it) } }
                withContext(Dispatchers.Main) { onPicked(files) }
            }
        }
    }
}

/**
 * The paperclip's "Take photo": the phone's camera app writes one picture to a file in this app's
 * cache (no camera permission needed, the camera app holds it), which is read in and deleted.
 */
class AndroidCameraPicker(
    private val hooks: ActivityHooks,
    private val scope: CoroutineScope,
) : FilePicker {
    override fun pick(onPicked: (List<PendingFile>) -> Unit) {
        val take = hooks.takePhoto ?: return onPicked(emptyList())
        take { file ->
            scope.launch {
                val photo = file?.let {
                    withContext(Dispatchers.IO) {
                        runCatching { it.readBytes().takeIf { bytes -> bytes.isNotEmpty() } }.getOrNull().also { _ -> it.delete() }
                    }
                }
                withContext(Dispatchers.Main) {
                    onPicked(photo?.let { listOf(PendingFile("photo.jpg", "image/jpeg", it)) } ?: emptyList())
                }
            }
        }
    }
}
