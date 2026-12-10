package dev.wildware.agents.app.feed

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.wildware.agents.DraftPrefix
import dev.wildware.agents.FileTransfer
import dev.wildware.agents.TransferState
import dev.wildware.agents.Uploads
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.Icons
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** The files going up; null where nothing can be sent, such as a preview. */
val LocalUploads = staticCompositionLocalOf<Uploads?> { null }

/** The words for an upload's progress: a download's, with how far in front. */
object UploadLabels {
    fun percent(t: FileTransfer): Int = if (t.total > 0) (t.done * 100 / t.total).toInt().coerceIn(0, 100) else 0

    /** "45% · 12 MB of 40 MB · 4 MB/s · 8 s left", or why it isn't going. */
    fun line(t: FileTransfer): String = when (val s = t.state) {
        TransferState.Preparing -> "Preparing…"
        TransferState.Waiting -> "Waiting to upload"
        TransferState.Running -> "${percent(t)}% · " + DownloadLabels.progress(t.done, t.total, t.bytesPerSecond, t.secondsLeft)
        is TransferState.Failed -> s.reason
    }
}

/** The upload of the file [id], read here and nowhere above, so a tick redraws only this. */
@Composable
internal fun rememberUpload(id: String?): State<FileTransfer?> {
    val uploads = LocalUploads.current
    val flow = remember(uploads, id) {
        if (id == null) null else uploads?.transfers?.map { list -> list.firstOrNull { it.id == id } }?.distinctUntilChanged()
    }
    return flow?.collectAsState(uploads?.transfers?.value?.firstOrNull { it.id == id }) ?: remember { mutableStateOf<FileTransfer?>(null) }
}

/** What the time of something still being sent says: "Not sent" once one of its files has failed. */
@Composable
internal fun pendingLabel(id: String, uploaded: Float?): String {
    val uploads = LocalUploads.current
    val item = id.removePrefix(DraftPrefix)
    val flow = remember(uploads, item) {
        uploads?.transfers?.map { list -> list.any { it.itemId == item && it.state is TransferState.Failed } }?.distinctUntilChanged()
    }
    val failed = flow?.collectAsState(false)?.value == true
    return if (failed) "Not sent" else sendingLabel(uploaded)
}

/** Cancel while it goes; Retry and Cancel once it has failed; "Remove" alone where Retry can't work. */
@Composable
private fun UploadActions(uploads: Uploads, t: FileTransfer) {
    val failed = t.state as? TransferState.Failed
    if (failed?.canRetry == false) {
        TextAction("Remove", "Cancel uploading ${t.name}") { uploads.cancelUpload(t.id) }
        return
    }
    if (failed != null) TextAction("Retry", "Upload ${t.name} again") { uploads.retryUpload(t.id) }
    CancelDownload("Cancel uploading ${t.name}") { uploads.cancelUpload(t.id) }
}

@Composable
private fun UploadProgress(t: FileTransfer, modifier: Modifier = Modifier) {
    val colors = AgentTheme.colors
    Column(modifier) {
        if (t.state !is TransferState.Failed) TransferBar(t.done, t.total, Modifier.padding(top = 4.dp))
        // Two lines where one won't do: on a phone the time left must not be what gets cut.
        Text(
            UploadLabels.line(t),
            Modifier.padding(top = 2.dp),
            color = if (t.state is TransferState.Failed) colors.error else colors.textMuted,
            style = AgentTheme.type.meta,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** A file going up, in the row its download chip or player will take. */
@Composable
fun UploadChip(t: FileTransfer, modifier: Modifier = Modifier) {
    val uploads = LocalUploads.current ?: return
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.medium
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceSunken)
            .border(1.dp, colors.border, shape)
            .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.ArrowUp, null, tint = colors.textMuted, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(t.name, color = colors.text, style = AgentTheme.type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            UploadProgress(t, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        Spacer(Modifier.width(4.dp))
        UploadActions(uploads, t)
    }
}

/** A picture or video going up, filling the place its thumbnail will take. */
@Composable
fun UploadTile(t: FileTransfer, modifier: Modifier = Modifier) {
    val uploads = LocalUploads.current ?: return
    val colors = AgentTheme.colors
    BoxWithConstraints(modifier.background(colors.surfaceSunken), contentAlignment = Alignment.Center) {
        // A small tile in a grid has room for how far and the buttons alone.
        val roomy = maxWidth >= 220.dp && maxHeight >= 110.dp
        val failed = t.state is TransferState.Failed
        Column(Modifier.widthIn(max = 360.dp).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            val words = when {
                roomy -> UploadLabels.line(t)
                t.state == TransferState.Running -> "${UploadLabels.percent(t)}%"
                else -> UploadLabels.line(t)
            }
            if (roomy) Text(t.name, color = colors.text, style = AgentTheme.type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!failed) TransferBar(t.done, t.total, Modifier.padding(vertical = 4.dp))
            Text(words, color = if (failed) colors.error else colors.textMuted, style = AgentTheme.type.meta, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) { UploadActions(uploads, t) }
        }
    }
}

/** One upload in the desktop's corner list. */
@Composable
internal fun UploadListRow(uploads: Uploads, t: FileTransfer) {
    val colors = AgentTheme.colors
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(t.name, color = colors.text, style = AgentTheme.type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            UploadProgress(t)
        }
        Spacer(Modifier.width(4.dp))
        UploadActions(uploads, t)
    }
}
