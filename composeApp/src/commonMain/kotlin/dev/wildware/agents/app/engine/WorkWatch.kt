package dev.wildware.agents.app.engine

import dev.wildware.agents.CardRef
import dev.wildware.agents.DashboardClient
import dev.wildware.agents.DashboardException
import dev.wildware.agents.WorkChange
import dev.wildware.agents.WorkDetailsView
import dev.wildware.agents.allWorkDetails
import dev.wildware.agents.app.feed.WorkEditState
import dev.wildware.agents.app.feed.WorkLink
import dev.wildware.agents.changeWork
import dev.wildware.agents.searchWork
import dev.wildware.agents.workDetails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Details on work (docs/WORK_DETAILS.md): every card's size, due date and links, read once when the
 * session starts and after a resync, then card by card as `card.work` says one changed. The feed
 * draws them from [details]; the thread's details section edits through [change] and searches
 * through [search], whose state is [edit]. No polling.
 */
class WorkWatch(
    private val client: DashboardClient,
    private val scope: CoroutineScope,
) {
    private val mutableDetails = MutableStateFlow<Map<CardRef, WorkDetailsView>>(emptyMap())
    val details: StateFlow<Map<CardRef, WorkDetailsView>> = mutableDetails.asStateFlow()

    private val mutableEdit = MutableStateFlow<WorkEditState?>(null)
    val edit: StateFlow<WorkEditState?> = mutableEdit.asStateFlow()

    private var loading: Job? = null
    private var searching: Job? = null

    /** Reads every card's details again. A server without them (older than migration 089) leaves none. */
    fun reload() {
        loading?.cancel()
        loading = scope.launch {
            try {
                mutableDetails.value = client.allWorkDetails().details.filterNot { it.empty }.associateBy { it.card }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Kept as it was: the next change or resync reads again.
            }
        }
    }

    /** The stream said [card]'s details changed: read that card again. */
    fun changed(card: CardRef) {
        scope.launch {
            try {
                put(client.workDetails(card))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                // Gone, or no longer readable: nothing to draw for it.
                if (failed is DashboardException && failed.status in setOf(403, 404)) drop(card)
            }
        }
    }

    /** Changes [card]'s details; the feed shows the answer at once, then the stream confirms it. */
    fun change(card: CardRef, change: WorkChange) {
        mutableEdit.value = editFor(card).copy(saving = true, problem = null)
        scope.launch {
            try {
                put(client.changeWork(card, change))
                mutableEdit.value = mutableEdit.value?.takeIf { it.cardId == card.id }?.let {
                    // A card just added as a blocker leaves the search, so the next one starts clean.
                    if (change.add.isNotEmpty()) it.copy(saving = false, query = "", results = emptyList()) else it.copy(saving = false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                mutableEdit.value = editFor(card).copy(saving = false, problem = problemOf(failed))
            }
        }
    }

    /** Looks for work cards by words, for [card] to wait on; a short pause first, so typing makes one read. */
    fun search(card: CardRef, query: String) {
        searching?.cancel()
        val words = query.trim()
        mutableEdit.value = editFor(card).copy(query = query, searching = words.isNotEmpty(), results = if (words.isEmpty()) emptyList() else editFor(card).results)
        if (words.isEmpty()) return
        searching = scope.launch {
            delay(SearchPauseMillis)
            try {
                val found = client.searchWork(words, SearchLimit)
                val links = found.filter { it.card != card }.map { WorkLink(it.card.kind, it.card.id, it.title.ifBlank { "Untitled card" }, open = it.status in Open, status = workStatus(it.status)) }
                mutableEdit.value = mutableEdit.value?.takeIf { it.cardId == card.id && it.query == query }?.copy(searching = false, results = links) ?: return@launch
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                mutableEdit.value = mutableEdit.value?.takeIf { it.cardId == card.id }?.copy(searching = false, problem = problemOf(failed)) ?: return@launch
            }
        }
    }

    /** Card [cardId]'s thread closed or moved on: its search and any problem go. Another card's stay. */
    fun closeEdit(cardId: String) {
        if (mutableEdit.value?.cardId != cardId) return
        searching?.cancel()
        mutableEdit.value = null
    }

    private fun editFor(card: CardRef): WorkEditState =
        mutableEdit.value?.takeIf { it.cardId == card.id } ?: WorkEditState(card.id)

    private fun put(read: WorkDetailsView) {
        mutableDetails.value = if (read.empty) mutableDetails.value - read.card else mutableDetails.value + (read.card to read)
    }

    private fun drop(card: CardRef) {
        if (card in mutableDetails.value) mutableDetails.value = mutableDetails.value - card
    }

    private fun problemOf(failed: Throwable) =
        if (failed is DashboardException) "Couldn't save that. ${failed.message}" else "Couldn't save that. Check the connection and try again."

    private companion object {
        val Open = setOf("todo", "in_progress", "blocked")
        const val SearchPauseMillis = 250L
        const val SearchLimit = 20
    }
}

/** Nothing set and no links: drawn as nothing. */
internal val WorkDetailsView.empty: Boolean
    get() = size == null && due == null && blockedBy.isEmpty() && blocks.isEmpty() && openBlockers == 0
