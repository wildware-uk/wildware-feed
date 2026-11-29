package dev.wildware.agents

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/*
 * Live statuses on threads (docs/THREAD_STATUS.md): each agent keeps one short line on a thread,
 * saying what it is doing, why it is blocked or what it waits on, and rewrites it as it goes.
 */

/** One agent's live status on one thread. [card] is the thread's own card: an update, a post or a question. */
@Serializable
data class ThreadStatusView(
    val card: CardRef,
    val projectId: String? = null,
    val agentId: String,
    val agentName: String? = null,
    /** "working", "blocked", "waiting" or "done"; anything newer is drawn as working. */
    val state: String = Working,
    /** Short markdown, at most 280 characters. */
    val text: String = "",
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
) {
    companion object {
        const val Working = "working"
        const val Blocked = "blocked"
        const val Waiting = "waiting"
        const val Done = "done"
    }
}

/** `GET /api/thread-statuses`. */
@Serializable
data class ThreadStatusesSnapshot(val seq: Long = 0, val statuses: List<ThreadStatusView> = emptyList())

/**
 * Every live status this person can see, by thread. A `thread_status.updated` event reads the
 * list again, small; a burst of changes makes one read. What is read replaces what was held, so a
 * replayed or doubled event is harmless.
 */
internal class ThreadStatusesReader(
    private val client: DashboardClient,
    private val scope: CoroutineScope,
    onChange: () -> Unit,
) : FeedReader(scope, onChange) {
    /** Newest first on each thread. */
    var byCard: Map<CardRef, List<ThreadStatusView>> = emptyMap(); private set

    /** Statuses cleared here and not yet read back cleared: hidden at once. */
    private val clearing = HashSet<Pair<CardRef, String>>()

    override val watched = setOf(EventType, AccessUpdated, StreamEvent.Resync)

    override suspend fun load(replace: Boolean) = apply(client.threadStatuses())

    internal fun apply(next: ThreadStatusesSnapshot) {
        byCard = next.statuses.sortedByDescending { it.updatedAt }.groupBy { it.card }
        seq = next.seq
        loaded = true
    }

    /** [card]'s statuses, newest first, without any this person just cleared. */
    fun on(card: CardRef): List<ThreadStatusView> {
        val all = byCard[card] ?: return emptyList()
        if (clearing.isEmpty()) return all
        return all.filter { (card to it.agentId) !in clearing }
    }

    /** Clears [agentId]'s status on [card]: gone at once, back if the server refuses. */
    fun clear(card: CardRef, agentId: String) {
        clearing += card to agentId
        onChange()
        scope.launch {
            try {
                client.clearThreadStatus(card, agentId)
                refreshNow(replace = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Refused or offline: it shows again, as the server still has it.
            } finally {
                clearing -= card to agentId
                onChange()
            }
        }
    }

    companion object {
        const val EventType = "thread_status.updated"
    }
}
