package dev.wildware.agents.app.feed

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.wildware.agents.DocMediaRefs
import dev.wildware.agents.FileTransfer
import dev.wildware.agents.Uploads
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/*
 * Uploaded files in a doc (server migration 088, docs/DOC_MEDIA.md). A doc's text is cut at each
 * `media:<id>` ref alone on its own line, and each piece is a row of the doc's list, so a picture far down the page loads
 * only when it scrolls near: the feed's own tiles, players and chips, with the feed's image cache.
 */

/** [body] cut into [docBody]'s pieces; a ref drawn in place with no caption is called by its file's name. */
@Composable
internal fun rememberDocPieces(body: String, media: Map<String, DocMediaItem>): List<DocMediaRefs.Piece> =
    remember(body, media) { DocMediaRefs.split(body) { r -> r.text.ifBlank { media[r.id]?.file?.name.orEmpty() } } }

/**
 * The doc's [pieces] as rows: its markdown between refs, and each ref alone on its line as its file.
 * A ref inside a list, a table or a sentence is a link in the text: a picture or video opens full
 * screen, and any other file downloads.
 */
internal fun LazyListScope.docBody(pieces: List<DocMediaRefs.Piece>, media: Map<String, DocMediaItem>) {
    itemsIndexed(pieces, contentType = { _, piece -> if (piece is DocMediaRefs.Piece.Text) "text" else "media" }) { _, piece ->
        when (piece) {
            is DocMediaRefs.Piece.Text -> {
                val outer = LocalUriHandler.current
                val open = rememberMediaLinkOpener(media)
                val links = remember(outer, open) {
                    object : UriHandler {
                        override fun openUri(uri: String) {
                            val id = DocMediaRefs.linkedId(uri)
                            if (id != null) open(id) else outer.openUri(uri)
                        }
                    }
                }
                CompositionLocalProvider(LocalUriHandler provides links) { MarkdownBody(piece.markdown) }
            }
            is DocMediaRefs.Piece.Media -> DocMediaBlock(piece.ref, media[piece.ref.id], Modifier.padding(vertical = 6.dp))
        }
    }
}

/** Opens a ref drawn as a link, by media id: a picture in the viewer, a video in the player, anything else as a download. */
@Composable
private fun rememberMediaLinkOpener(media: Map<String, DocMediaItem>): (String) -> Unit {
    val ui = LocalFeedUi.current
    val handler = LocalMediaHandler.current
    val auth = LocalMediaAuth.current
    val scope = rememberCoroutineScope()
    return remember(media, ui, handler, auth) {
        { id ->
            val item = media[id]
            val tile = item?.tile?.takeIf { !it.isPlaceholder }
            val video = tile?.video
            when {
                item == null -> ui?.toast = "That file is unavailable."
                tile != null && video == null -> ui?.viewer = Gallery(listOf(tile), 0)
                video != null && playsVideoInApp -> ui?.playing = video
                handler == null -> ui?.toast = "Can't open files here."
                video != null -> scope.launch {
                    ui?.toast = "Opening the video…"
                    ui?.toast = handOver { handler.open(video, auth) }
                }
                handler.downloadManager != null -> {
                    handler.downloadManager!!.start(item.file, auth)
                    ui?.toast = "Downloading ${item.file.name}…"
                }
                else -> scope.launch {
                    ui?.toast = "Downloading ${item.file.name}…"
                    ui?.toast = handOver { handler.save(item.file, auth) }
                }
            }
        }
    }
}

/**
 * One ref, drawn as its file: `![caption](media:<id>)` a picture or video (a tap opens the viewer) or
 * a sound's player; `[name](media:<id>)`, and any file that isn't one of those, a chip to save it.
 * Media the doc can't find shows as unavailable.
 */
@Composable
fun DocMediaBlock(ref: DocMediaRefs.Ref, item: DocMediaItem?, modifier: Modifier = Modifier) {
    Column(modifier.widthIn(max = 560.dp).fillMaxWidth()) {
        val tile = item?.tile
        val sound = item?.sound
        when {
            item == null -> NotReadyMediaRow(NotReady.Failed, ref.text.ifBlank { null })
            ref.embed && tile != null -> {
                MediaGrid(listOf(if (ref.text.isNotBlank() && !tile.isPlaceholder) tile.copy(altText = ref.text) else tile))
                // The tile already shows the file's name; a caption that only repeats it is left out.
                if (ref.text.isNotBlank() && ref.text != item.file.name) MetaText(ref.text, Modifier.padding(top = 4.dp))
            }
            ref.embed && sound != null -> Sounds(listOf(sound))
            else -> Files(listOf(item.file))
        }
    }
}

/**
 * The editor's uploads, for their chips: Cancel and Retry go to the engine. Its list is empty: each
 * chip is handed its own transfer.
 */
internal class DocUploads(private val ui: FeedUi) : Uploads {
    override val transfers: StateFlow<List<FileTransfer>> = MutableStateFlow(emptyList())
    override fun cancelUpload(id: String) = ui.emit(FeedEvent.Docs(DocsAction.CancelUpload(id)))
    override fun retryUpload(id: String) = ui.emit(FeedEvent.Docs(DocsAction.RetryUpload(id)))
    override fun clearFailed() = Unit
}
