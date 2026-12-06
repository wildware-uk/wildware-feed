package dev.wildware.agents.app.engine

import dev.wildware.agents.CardRef
import dev.wildware.agents.DashboardClient
import dev.wildware.agents.DashboardException
import dev.wildware.agents.app.feed.FollowState
import dev.wildware.agents.app.feed.Follower
import dev.wildware.agents.setThreadFollower
import dev.wildware.agents.threadFollowers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The "Who hears this" list while it is open (docs/THREAD_FOLLOWERS.md): read when it opens and
 * again when the server says this thread's followers changed. No polling.
 */
class FollowWatch(
    private val client: DashboardClient,
    private val scope: CoroutineScope,
) {
    private val mutable = MutableStateFlow<FollowState?>(null)
    val state: StateFlow<FollowState?> = mutable.asStateFlow()

    private var reading: Job? = null

    fun open(card: CardRef, title: String) {
        mutable.value = FollowState(card.kind, card.id, title)
        read(card)
    }

    fun close() {
        reading?.cancel()
        mutable.value = null
    }

    /** The stream said [card]'s followers changed: read again, only when that list is the one open. */
    fun changed(card: CardRef) {
        val open = mutable.value ?: return
        if (open.kind == card.kind && open.id == card.id) read(card)
    }

    /** Adds the agent [agentId] to the thread, or takes it off. */
    fun set(agentId: String, follows: Boolean) {
        val open = mutable.value ?: return
        if (open.saving) return
        mutable.value = open.copy(saving = true, problem = null)
        val card = CardRef(open.kind, open.id)
        scope.launch {
            try {
                client.setThreadFollower(card, agentId, follows)
                if (mutable.value?.id == open.id) mutable.value = mutable.value?.copy(saving = false)
                read(card)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                if (mutable.value?.id == open.id) mutable.value = mutable.value?.copy(saving = false, problem = problemOf(failed, if (follows) "add it" else "take it off"))
            }
        }
    }

    private fun read(card: CardRef) {
        reading?.cancel()
        reading = scope.launch {
            try {
                val read = client.threadFollowers(card)
                val open = mutable.value ?: return@launch
                if (open.id != card.id) return@launch
                mutable.value = open.copy(
                    loaded = true,
                    followers = read.followers.map { Follower(it.agentId, it.name.ifBlank { "An agent" }, viaChannel = it.via != "thread", canRemove = it.canRemove, hue = hue(it.agentId)) },
                    candidates = read.candidates.filter { it.canRead }.map { Follower(it.agentId, it.name.ifBlank { "An agent" }, viaChannel = false, canRemove = false, hue = hue(it.agentId)) },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                if (mutable.value?.id == card.id) mutable.value = mutable.value?.copy(loaded = true, problem = problemOf(failed, "read who hears this"))
            }
        }
    }

    private fun problemOf(failed: Throwable, what: String) =
        if (failed is DashboardException) "Couldn't $what. ${failed.message}" else "Couldn't $what. Check the connection and try again."
}
