package dev.wildware.agents.app.feed

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.Icons
import dev.wildware.agents.app.design.pressable
import dev.wildware.agents.FileTransfer
import dev.wildware.agents.TransferState
import dev.wildware.agents.Uploads
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** How a download is going. */
sealed interface DownloadState {
    data object Running : DownloadState
    data object Done : DownloadState
    data class Failed(val reason: String) : DownloadState
    data object Cancelled : DownloadState
}

/** One file coming down, as the chip and the downloads list show it. [id] is the media id. */
@Immutable
data class Download(
    val id: String,
    val name: String,
    /** Where it is going (or went): the full path, with the name it got. */
    val target: String,
    val done: Long,
    /** The whole size, when the dashboard said. */
    val total: Long?,
    /** Bytes a second, smoothed over about two seconds. */
    val bytesPerSecond: Long,
    val secondsLeft: Long?,
    val state: DownloadState,
) {
    val running: Boolean get() = state == DownloadState.Running
    val finished: Boolean get() = state != DownloadState.Running
}

/**
 * Downloads that belong to the whole app, not to any screen: they go on whatever page is open, and
 * stop only on Cancel or when the app quits.
 */
interface Downloads {
    /** Newest first. */
    val all: StateFlow<List<Download>>

    /** Starts [file]; returns at once. A file already coming down is left alone. */
    fun start(file: FileAttachment, auth: MediaAuth?)

    fun cancel(id: String)

    /** Starts a failed or cancelled one again, from where it got to when it can. */
    fun retry(id: String)

    /** Forgets the ones that are over. */
    fun clearFinished()

    /** Shows a finished file in its folder. False when it can't. */
    fun showInFolder(id: String): Boolean
}

/** Just the download of [id]: a screen that shows one file reads only this, so a tick redraws only it. */
fun Downloads.watch(id: String): Flow<Download?> = all.map { list -> list.firstOrNull { it.id == id } }.distinctUntilChanged()

/** The words for a download's progress. */
object DownloadLabels {
    /** "12.3 MB", "494 MB", "3 KB". */
    fun bytes(n: Long): String {
        if (n < 1024) return "$n B"
        val units = listOf("KB", "MB", "GB", "TB")
        var value = n.toDouble()
        var unit = -1
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        val tenths = kotlin.math.round(value * 10).toLong()
        val text = if (value >= 100 || tenths % 10 == 0L) (tenths / 10).toString() else "${tenths / 10}.${tenths % 10}"
        return "$text ${units[unit]}"
    }

    /** "12 s left", "1 min left", "1 h 5 min left". */
    fun timeLeft(seconds: Long): String = when {
        seconds < 60 -> "${maxOf(1, seconds)} s left"
        seconds < 3600 -> "${(seconds + 59) / 60} min left"
        else -> "${seconds / 3600} h ${(seconds % 3600 + 59) / 60} min left"
    }

    /** "12.3 MB of 494 MB · 4.2 MB/s · 1 min left". */
    fun progress(d: Download): String = progress(d.done, d.total, d.bytesPerSecond, d.secondsLeft)

    fun progress(done: Long, total: Long?, bytesPerSecond: Long, secondsLeft: Long?): String = buildList {
        add(if (total != null) "${bytes(done)} of ${bytes(total)}" else bytes(done))
        if (bytesPerSecond > 0) add("${bytes(bytesPerSecond)}/s")
        secondsLeft?.let { add(timeLeft(it)) }
    }.joinToString(" · ")

    /** The one line under a download's name, whatever state it is in. */
    fun line(d: Download): String = when (val s = d.state) {
        DownloadState.Running -> progress(d)
        DownloadState.Done -> "Saved as ${d.target.substringAfterLast('/').substringAfterLast('\\')}"
        is DownloadState.Failed -> s.reason
        DownloadState.Cancelled -> "Cancelled"
    }
}

/** The download of [file], read here and nowhere above, or null when none (or no downloads on this device). */
@Composable
internal fun rememberDownload(file: FileAttachment): State<Download?> {
    val downloads = LocalMediaHandler.current?.downloadManager
    val flow = remember(downloads, file.id) { downloads?.watch(file.id) }
    return flow?.collectAsState(null) ?: remember { mutableStateOf<Download?>(null) }
}

/** A thin bar with the progress line under it. Indeterminate when the size is not known. */
@Composable
internal fun DownloadProgress(d: Download, modifier: Modifier = Modifier) {
    val colors = AgentTheme.colors
    Column(modifier) {
        TransferBar(d.done, d.total, Modifier.padding(top = 4.dp))
        MetaText(DownloadLabels.progress(d), Modifier.padding(top = 2.dp), color = colors.textMuted)
    }
}

/** The thin bar of a file on its way, down or up. */
@Composable
internal fun TransferBar(done: Long, total: Long?, modifier: Modifier = Modifier) {
    val colors = AgentTheme.colors
    val bar = modifier.fillMaxWidth().heightIn(max = 3.dp)
    if (total != null && total > 0) {
        LinearProgressIndicator(
            progress = { (done.toFloat() / total).coerceIn(0f, 1f) },
            modifier = bar,
            color = colors.accent,
            trackColor = colors.border,
        )
    } else {
        LinearProgressIndicator(modifier = bar, color = colors.accent, trackColor = colors.border)
    }
}

/** A small text button ("Retry", "Show in folder"). */
@Composable
internal fun TextAction(label: String, spoken: String, onClick: () -> Unit) {
    Text(
        label,
        Modifier
            .clip(AgentTheme.shapes.pill)
            .pressable(spoken, AgentTheme.shapes.pill, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        color = AgentTheme.colors.accent,
        style = AgentTheme.type.label,
    )
}

/** The × that stops a download. */
@Composable
internal fun CancelDownload(spoken: String, onClick: () -> Unit) {
    val shape = AgentTheme.shapes.small
    Box(Modifier.clip(shape).pressable(spoken, shape, onClick = onClick).padding(6.dp), contentAlignment = Alignment.Center) {
        Icon(Icons.Close, null, tint = AgentTheme.colors.textMuted, modifier = Modifier.size(16.dp))
    }
}

/**
 * The top-corner button for downloads and uploads, on a device that has a download manager (a
 * desktop), shown once there is one: a spinner while any is on its way. It opens a list of them.
 */
@Composable
fun DownloadsButton() {
    val downloads = LocalMediaHandler.current?.downloadManager ?: return
    val uploads = LocalUploads.current
    val down by downloads.all.collectAsState()
    val all = uploads?.transfers?.collectAsState()?.value.orEmpty()
    val up = all.filterNot { it.dismissed }
    if (down.isEmpty() && up.isEmpty()) return
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.small
    var open by remember { mutableStateOf(false) }
    val running = down.count { it.running } + up.count { it.state !is TransferState.Failed }
    val name = if (up.isEmpty()) "Downloads" else "Transfers"
    Box {
        Box(
            Modifier.clip(shape).pressable(if (running > 0) "$name, $running running" else name, shape) { open = !open },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Download, null, tint = if (running > 0) colors.text else colors.textMuted, modifier = Modifier.size(18.dp))
            if (running > 0) {
                CircularProgressIndicator(
                    Modifier.size(10.dp).align(Alignment.Center).offset(x = 9.dp, y = (-8).dp),
                    color = colors.accent,
                    strokeWidth = 1.5.dp,
                )
            }
        }
        if (open) {
            Popup(
                alignment = Alignment.TopStart,
                offset = androidx.compose.ui.unit.IntOffset(0, 80),
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = true),
            ) { TransfersPanel(name, downloads, down, uploads, up) }
        }
    }
}

@Composable
private fun TransfersPanel(title: String, downloads: Downloads, down: List<Download>, uploads: Uploads?, up: List<FileTransfer>) {
    val colors = AgentTheme.colors
    val shape = AgentTheme.shapes.large
    Column(
        Modifier
            .width(340.dp)
            .clip(shape)
            .background(colors.surfaceRaised)
            .border(1.dp, colors.borderStrong, shape),
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f).semantics { heading() }, color = colors.text, style = AgentTheme.type.label)
            if (down.any { it.finished } || up.any { it.state is TransferState.Failed }) {
                TextAction("Clear finished", "Clear finished ${title.lowercase()}") {
                    downloads.clearFinished()
                    uploads?.clearFailed()
                }
            }
        }
        Box(Modifier.fillMaxWidth().heightIn(max = 1.dp).background(colors.border))
        LazyColumn(Modifier.heightIn(max = 420.dp)) {
            if (uploads != null) items(up, key = { it.id }) { t -> UploadListRow(uploads, t) }
            items(down, key = { it.id }) { d -> DownloadRow(downloads, d) }
        }
    }
}

@Composable
private fun DownloadRow(downloads: Downloads, d: Download) {
    val colors = AgentTheme.colors
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(d.name, color = colors.text, style = AgentTheme.type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (d.running) DownloadProgress(d) else MetaText(DownloadLabels.line(d), color = colors.textMuted)
        }
        Spacer(Modifier.width(4.dp))
        when (d.state) {
            DownloadState.Running -> CancelDownload("Cancel ${d.name}") { downloads.cancel(d.id) }
            DownloadState.Done -> TextAction("Show in folder", "Show ${d.name} in its folder") { downloads.showInFolder(d.id) }
            else -> TextAction("Retry", "Download ${d.name} again") { downloads.retry(d.id) }
        }
    }
}
