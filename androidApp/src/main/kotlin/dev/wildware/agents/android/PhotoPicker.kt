package dev.wildware.agents.android

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import dev.wildware.agents.app.feed.CameraPhoto
import java.io.ByteArrayOutputStream
import java.io.File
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
 * cache (no camera permission needed, the camera app holds it). It is read in, turned upright,
 * made smaller and re-encoded ([CameraPhoto]), which leaves its metadata, location included,
 * behind; the file is deleted.
 */
class AndroidCameraPicker(
    private val hooks: ActivityHooks,
    private val scope: CoroutineScope,
) : FilePicker {
    override fun pick(onPicked: (List<PendingFile>) -> Unit) {
        val take = hooks.takePhoto ?: return onPicked(emptyList())
        take { file ->
            scope.launch {
                val photo = file?.let { taken ->
                    withContext(Dispatchers.IO) { runCatching { upright(taken) }.getOrNull().also { taken.delete() } }
                }
                withContext(Dispatchers.Main) {
                    onPicked(photo?.let { listOf(PendingFile("photo.jpg", "image/jpeg", it)) } ?: emptyList())
                }
            }
        }
    }

    /** The photo as upright JPEG bytes, or null when it can't be read. Nothing of the original file's metadata is kept. */
    private fun upright(file: File): ByteArray? {
        val orientation = ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply { inSampleSize = CameraPhoto.sampleSize(bounds.outWidth, bounds.outHeight) }
        val decoded = BitmapFactory.decodeFile(file.path, options) ?: return null
        val (width, height) = CameraPhoto.fit(decoded.width, decoded.height)
        var scale = width.toFloat() / decoded.width
        while (true) {
            val matrix = Matrix().apply { orient(orientation); postScale(scale, scale) }
            val bitmap = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, CameraPhoto.JpegQuality, it) }.toByteArray()
            if (bitmap !== decoded) bitmap.recycle()
            if (bytes.size <= CameraPhoto.MaxBytes || scale < 0.05f) return bytes
            scale *= 0.7f
        }
    }

    /** Turns what the camera stored sideways upright, by its EXIF orientation. */
    private fun Matrix.orient(orientation: Int) {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> { postRotate(180f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(-90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(-90f)
        }
    }
}
