package dev.wildware.agents.app.engine

import dev.wildware.agents.DashboardClient
import dev.wildware.agents.DashboardException
import dev.wildware.agents.DocAuthor
import dev.wildware.agents.DocChange
import dev.wildware.agents.DocPage
import dev.wildware.agents.DocSave
import dev.wildware.agents.DocMediaRefs
import dev.wildware.agents.DocView
import dev.wildware.agents.FileTransfer
import dev.wildware.agents.MediaView
import dev.wildware.agents.TransferState
import dev.wildware.agents.app.feed.DocAttached
import dev.wildware.agents.app.feed.DocBacklink
import dev.wildware.agents.app.feed.DocMediaItem
import dev.wildware.agents.app.feed.DocConflict
import dev.wildware.agents.app.feed.DocItem
import dev.wildware.agents.app.feed.DocVersionItem
import dev.wildware.agents.app.feed.DocsAction
import dev.wildware.agents.app.feed.DocsState
import dev.wildware.agents.app.feed.OpenDoc
import dev.wildware.agents.app.feed.PendingFile
import dev.wildware.agents.app.feed.ViewedVersion
import dev.wildware.agents.createDoc
import dev.wildware.agents.deleteDoc
import dev.wildware.agents.doc
import dev.wildware.agents.docByTitle
import dev.wildware.agents.docVersion
import dev.wildware.agents.docVersions
import dev.wildware.agents.docs
import dev.wildware.agents.isIndexTitle
import dev.wildware.agents.restoreDoc
import dev.wildware.agents.saveDoc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The Docs tab while it is on screen (server migration 076): the channel's docs, read when it opens
 * and again whenever the live stream says a doc there changed ([changes]), and the doc open.
 *
 * An open doc someone else saves is read again at once, unless it is being edited: then it only
 * says a newer version is there, and the save asks to merge. A save the dashboard refuses as stale
 * comes back as a [DocConflict] with both texts; nothing is saved over the other person's.
 *
 * Files attached while editing (server migration 088) go up one by one, each shown as an upload chip;
 * once one is up, its `media:<id>` ref waits in [OpenDoc.attached] for the editor to put in at the cursor.
 */
class DocsWatch(
    private val client: DashboardClient,
    private val scope: CoroutineScope,
    private val changes: Flow<DocChange>,
    /** "5m ago", for a time in epoch milliseconds. */
    private val ago: (Long) -> String,
    /** A doc's file, ready to draw. */
    private val mediaItem: (MediaView) -> DocMediaItem,
) {
    private val mutable = MutableStateFlow(DocsState())
    val state: StateFlow<DocsState> = mutable.asStateFlow()

    private var live: Job? = null
    private var listing: Job? = null
    /** The tab was just put on screen: once the list is read, open the Index if nothing else is open. */
    private var openIndex = false

    /** The channel's id, from its last list: a live change names its channel by id. */
    private var channelId: String? = null

    /** Each file going up from the editor, by its key, and its job: kept to retry it. */
    private val uploading = mutableMapOf<String, Pair<PendingFile, Job?>>()
    private var uploadCount = 0

    fun handle(action: DocsAction) {
        when (action) {
            is DocsAction.Show -> show(action.channel)
            is DocsAction.Search -> search(action.query)
            is DocsAction.Open -> open(action.id)
            is DocsAction.OpenTitle -> openTitle(action.channel, action.title)
            DocsAction.Close -> mutable.value = mutable.value.copy(open = null, opening = null, missing = null)
            is DocsAction.Create -> create(action.title)
            DocsAction.WriteIndex -> writeIndex()
            // Leaving an unsaved Index closes it: nothing was ever saved.
            is DocsAction.Edit -> {
                // Leaving the editor stops its uploads: their refs have nowhere to go.
                if (!action.on) dropUploads()
                if (!action.on && mutable.value.open?.draft == true) mutable.value = mutable.value.copy(open = null)
                else openDoc { it.copy(editing = action.on, newerVersion = if (action.on) it.newerVersion else null, problem = null) }
            }
            is DocsAction.Save -> save(action.title, action.body, action.baseVersion)
            DocsAction.Delete -> delete()
            is DocsAction.History -> history(action.open)
            is DocsAction.ViewVersion -> view(action.version)
            is DocsAction.Restore -> restore(action.version)
            DocsAction.DismissConflict -> openDoc { it.copy(conflict = null) }
            is DocsAction.Attach -> action.files.forEach(::attach)
            is DocsAction.Inserted -> openDoc { it.copy(attached = it.attached.filter { a -> a.key != action.key }) }
            is DocsAction.CancelUpload -> cancelUpload(action.key)
            is DocsAction.RetryUpload -> retryUpload(action.key)
            is DocsAction.Stripped -> openDoc { it.copy(gone = it.gone - action.ids) }
            DocsAction.DismissProblem -> {
                mutable.value = mutable.value.copy(problem = null, missing = null)
                openDoc { it.copy(problem = null) }
            }
        }
    }

    /** Shows [channel]'s docs, or (null) stops reading them: the tab is off screen. */
    @OptIn(FlowPreview::class)
    private fun show(channel: String?) {
        if (channel == null) {
            live?.cancel()
            live = null
            return
        }
        if (channel == mutable.value.channel && live != null) return
        live?.cancel()
        openIndex = true
        if (channel != mutable.value.channel) {
            channelId = null
            mutable.value = DocsState(channel = channel)
        }
        live = scope.launch {
            launch { list() }
            changes.filter { it.change == "resync" || it.projectId == channelId || channelId == null }.collect { changed(it) }
        }
    }

    private fun changed(change: DocChange) {
        launchList()
        val open = mutable.value.open ?: return
        if (change.change != "resync" && change.docId != open.id) return
        if (change.change == "deleted") {
            mutable.value = mutable.value.copy(open = null, problem = "“${open.title}” was deleted.")
            return
        }
        if (change.change != "resync" && change.version <= open.version) return
        if (open.editing) {
            // Their words never replace what is being typed: the save will ask to merge.
            if (change.version > open.version) openDoc { it.copy(newerVersion = change.version) }
        } else {
            scope.launch { reload(open.id) }
        }
    }

    private fun search(query: String) {
        if (query == mutable.value.query) return
        mutable.value = mutable.value.copy(query = query)
        launchList()
    }

    private fun launchList() {
        listing?.cancel()
        listing = scope.launch { list() }
    }

    private suspend fun list() {
        val channel = mutable.value.channel ?: return
        val query = mutable.value.query
        mutable.value = mutable.value.copy(loading = true)
        try {
            val read = client.docs(channel, query.ifBlank { null })
            if (mutable.value.channel != channel || mutable.value.query != query) return
            channelId = read.projectId.ifEmpty { null }
            // The Index leads, whatever the order the server gave.
            val docs = read.docs.map(::itemOf).sortedBy { !it.index }
            val template = read.indexTemplate?.takeIf { docs.none { it.index } }
            mutable.value = mutable.value.copy(docs = docs, canEdit = read.canEdit, loaded = true, loading = false, problem = null, indexTemplate = template)
            if (openIndex && query.isBlank()) {
                openIndex = false
                val index = docs.firstOrNull { it.index }
                val now = mutable.value
                if (index != null && now.open == null && now.opening == null && now.missing == null) open(index.id)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Throwable) {
            if (mutable.value.channel == channel) mutable.value = mutable.value.copy(loaded = true, loading = false, problem = problemOf(failed, "read this channel's docs"))
        }
    }

    private fun open(id: String) {
        mutable.value = mutable.value.copy(opening = id, missing = null)
        scope.launch { reload(id, opening = true) }
    }

    private suspend fun reload(id: String, opening: Boolean = false) {
        try {
            val page = client.doc(id)
            if (opening && mutable.value.opening != id) return
            if (!opening && mutable.value.open?.id != id) return
            showPage(page, keep = mutable.value.open?.takeIf { it.id == id })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Throwable) {
            mutable.value = mutable.value.copy(opening = null, problem = problemOf(failed, "open this doc"))
        }
    }

    /** A [[link]]: the doc titled [title] in [channel], made now when it is missing and this person may. */
    private fun openTitle(channel: String, title: String) {
        mutable.value = mutable.value.copy(opening = title, missing = null)
        scope.launch {
            try {
                val found = client.docByTitle(channel, title)
                if (mutable.value.opening != title) return@launch
                when {
                    found != null -> showPage(found, keep = null)
                    mutable.value.canEdit || mutable.value.channel != channel -> try {
                        showPage(client.createDoc(channel, title), keep = null, editing = true)
                        launchList()
                    } catch (refused: DashboardException) {
                        // May only read: say the doc isn't written yet rather than fail.
                        if (refused.status == 403) mutable.value = mutable.value.copy(opening = null, missing = title) else throw refused
                    }
                    else -> mutable.value = mutable.value.copy(opening = null, missing = title)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                mutable.value = mutable.value.copy(opening = null, problem = problemOf(failed, "open “$title”"))
            }
        }
    }

    private fun create(title: String) {
        val channel = mutable.value.channel ?: return
        val name = title.trim()
        if (name.isEmpty()) return
        mutable.value = mutable.value.copy(opening = name, problem = null)
        scope.launch {
            try {
                showPage(client.createDoc(channel, name), keep = null, editing = true)
                launchList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                mutable.value = mutable.value.copy(opening = null, problem = problemOf(failed, "make “$name”"))
            }
        }
    }

    /** The editor, on the template: the channel's first Index, saved only when this person saves it. */
    private fun writeIndex() {
        val template = mutable.value.indexTemplate ?: return
        if (!mutable.value.canEdit) return
        mutable.value = mutable.value.copy(
            open = OpenDoc(id = "", title = "Index", body = template, version = 0, canEdit = true, editing = true, draft = true),
            opening = null,
            missing = null,
        )
    }

    private fun save(title: String, body: String, baseVersion: Long) {
        val open = mutable.value.open ?: return
        // Saving closes the editor, which would cancel a file still going up: Save waits for it.
        if (open.waitingUploads > 0) return
        if (open.draft) return saveDraft(title, body)
        openDoc { it.copy(saving = true, problem = null) }
        scope.launch {
            try {
                val renamed = title.trim().takeIf { it.isNotEmpty() && it != open.title }
                when (val result = client.saveDoc(open.id, baseVersion, body, renamed)) {
                    is DocSave.Saved -> {
                        showPage(result.page, keep = null)
                        launchList()
                    }
                    is DocSave.Conflict -> openDoc {
                        it.copy(
                            saving = false,
                            conflict = DocConflict(
                                theirs = result.current.body, theirsTitle = result.current.title, theirsVersion = result.current.version,
                                theirsBy = result.current.updatedBy?.name ?: "Someone", mine = body, mineTitle = title,
                            ),
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                saveFailed(failed)
            }
        }
    }

    /** The first save of a drafted Index creates it. */
    private fun saveDraft(title: String, body: String) {
        val channel = mutable.value.channel ?: return
        openDoc { it.copy(saving = true, problem = null) }
        scope.launch {
            try {
                showPage(client.createDoc(channel, title.trim().ifEmpty { "Index" }, body), keep = null)
                launchList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                saveFailed(failed)
            }
        }
    }

    private fun delete() {
        val open = mutable.value.open ?: return
        scope.launch {
            try {
                client.deleteDoc(open.id)
                mutable.value = mutable.value.copy(open = null)
                launchList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                openDoc { it.copy(problem = problemOf(failed, "delete it")) }
            }
        }
    }

    private fun history(on: Boolean) {
        val open = mutable.value.open ?: return
        if (!on) {
            openDoc { it.copy(history = null, viewing = null) }
            return
        }
        openDoc { it.copy(history = it.history ?: emptyList()) }
        scope.launch {
            try {
                val read = client.docVersions(open.id)
                openDoc { doc ->
                    if (doc.id != open.id || doc.history == null) doc
                    else doc.copy(history = read.versions.map { v ->
                        DocVersionItem(v.version, v.title, nameOf(v.savedBy), v.savedBy?.kind == "agent", ago(v.savedAtMillis), v.restoredFrom, v.size)
                    })
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                openDoc { it.copy(problem = problemOf(failed, "read its history")) }
            }
        }
    }

    private fun view(version: Long?) {
        val open = mutable.value.open ?: return
        if (version == null) {
            openDoc { it.copy(viewing = null) }
            return
        }
        scope.launch {
            try {
                val v = client.docVersion(open.id, version)
                openDoc { if (it.id != open.id) it else it.copy(viewing = ViewedVersion(v.version, v.title, v.body.orEmpty(), nameOf(v.savedBy), ago(v.savedAtMillis), mediaOf(v.media))) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                openDoc { it.copy(problem = problemOf(failed, "read version $version")) }
            }
        }
    }

    private fun restore(version: Long) {
        val open = mutable.value.open ?: return
        openDoc { it.copy(saving = true, problem = null) }
        scope.launch {
            try {
                when (val result = client.restoreDoc(open.id, version, open.version)) {
                    is DocSave.Saved -> {
                        showPage(result.page, keep = null)
                        launchList()
                    }
                    // Someone saved since this was read: show theirs, then the person can restore again.
                    is DocSave.Conflict -> {
                        reload(open.id)
                        openDoc { it.copy(saving = false, problem = "${result.current.updatedBy?.name ?: "Someone"} saved a newer version first. Look again, then restore.") }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                openDoc { it.copy(saving = false, problem = problemOf(failed, "restore version $version")) }
            }
        }
    }

    private fun showPage(page: DocPage, keep: OpenDoc?, editing: Boolean = false) {
        val d = page.doc
        // Files still going up from this doc's editor stay with it, and so do the ones that just went up.
        val stillEditing = editing || (keep?.editing == true && page.canEdit)
        val same = mutable.value.open?.takeIf { stillEditing && (it.id == d.id || it.draft) }
        if (same == null) dropUploads()
        mutable.value = mutable.value.copy(
            opening = null,
            missing = null,
            open = OpenDoc(
                id = d.id, title = d.title, body = d.body, version = d.version,
                savedBy = nameOf(d.updatedBy), savedByAgent = d.updatedBy?.kind == "agent", savedAgo = ago(d.updatedAtMillis),
                canEdit = page.canEdit, backlinks = page.backlinks.map { DocBacklink(it.id, it.title) },
                editing = stillEditing,
                // An open History list is read again for the new version.
                history = null,
                media = (same?.media ?: emptyMap()) + mediaOf(page.media),
                uploads = same?.uploads ?: emptyList(),
                attached = same?.attached ?: emptyList(),
            ),
        )
        if (keep?.history != null) history(true)
    }

    /** The page's media by id. Media that is gone is left out, so its ref is drawn as unavailable. */
    private fun mediaOf(media: List<MediaView>): Map<String, DocMediaItem> = media.filterNot { it.missing }.associate { it.id to mediaItem(it) }

    /** Sends [file] up for the doc being edited. */
    private fun attach(file: PendingFile) {
        val open = mutable.value.open ?: return
        if (!open.editing) return
        val key = "doc-upload-${++uploadCount}"
        uploading[key] = file to null
        startUpload(key, file)
    }

    private fun startUpload(key: String, file: PendingFile) {
        setTransfer(FileTransfer(key, "doc", 0, file.name, 0, file.size, 0, null, TransferState.Running))
        val job = scope.launch {
            try {
                var shown = -1L
                val media = client.uploadMedia(dev.wildware.agents.Attachment(file.name, file.mimeType, file.source)) { bytes ->
                    // Redrawn in whole percents at most.
                    val percent = if (file.size > 0) bytes * 100 / file.size else 0
                    if (percent != shown) {
                        shown = percent
                        setTransfer(FileTransfer(key, "doc", 0, file.name, bytes, file.size, 0, null, TransferState.Running))
                    }
                }
                uploading.remove(key)
                mutable.update { state ->
                    val open = state.open ?: return@update state
                    state.copy(open = open.copy(
                        uploads = open.uploads.filter { it.id != key },
                        media = open.media + (media.id to mediaItem(media)),
                        attached = open.attached + DocAttached(key, DocMediaRefs.markdownFor(media.id, media.filename ?: file.name, media.kind)),
                    ))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                val reason = (failed as? DashboardException)?.message?.takeIf { it.isNotBlank() } ?: "Couldn't upload. Check the connection."
                setTransfer(FileTransfer(key, "doc", 0, file.name, 0, file.size, 0, null, TransferState.Failed(reason)))
            }
        }
        uploading[key] = file to job
    }

    /** Shows [t] in place of the upload with its id, or adds it. */
    private fun setTransfer(t: FileTransfer) = mutable.update { state ->
        val open = state.open ?: return@update state
        val list = if (open.uploads.any { it.id == t.id }) open.uploads.map { if (it.id == t.id) t else it } else open.uploads + t
        state.copy(open = open.copy(uploads = list))
    }

    private fun dropUploads() {
        uploading.values.forEach { it.second?.cancel() }
        uploading.clear()
        openDoc { it.copy(uploads = emptyList(), attached = emptyList()) }
    }

    private fun cancelUpload(key: String) {
        uploading.remove(key)?.second?.cancel()
        openDoc { it.copy(uploads = it.uploads.filter { t -> t.id != key }) }
    }

    private fun retryUpload(key: String) {
        val file = uploading[key]?.first ?: return
        startUpload(key, file)
    }

    private inline fun openDoc(change: (OpenDoc) -> OpenDoc) {
        val open = mutable.value.open ?: return
        mutable.value = mutable.value.copy(open = change(open))
    }

    private fun itemOf(d: DocView) =
        DocItem(d.id, d.title, nameOf(d.updatedBy), d.updatedBy?.kind == "agent", ago(d.updatedAtMillis), d.size, index = isIndexTitle(d.title))

    private fun nameOf(who: DocAuthor?) = who?.name?.ifBlank { null } ?: "Someone"

    /**
     * A save was refused. One naming media that is gone (swept, or never there) says so in plain
     * words, and the editor takes its ref out, so the next save goes through.
     */
    private fun saveFailed(failed: Throwable) {
        val gone = (failed as? DashboardException)?.message?.let(DocMediaRefs::refusedId)
        if (gone != null) openDoc { it.copy(saving = false, problem = "That file is gone. Attach it again.", gone = it.gone + gone) }
        else openDoc { it.copy(saving = false, problem = problemOf(failed, "save it")) }
    }

    private fun problemOf(failed: Throwable, what: String) =
        if (failed is DashboardException) "Couldn't $what. ${failed.message}" else "Couldn't $what. Check the connection and try again."
}
