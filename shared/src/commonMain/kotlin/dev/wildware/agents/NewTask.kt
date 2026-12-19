package dev.wildware.agents

import kotlinx.coroutines.CancellationException

/*
 * A task made in one go from the "New task" form: a post in a channel, then its work state,
 * assignees, size and due date. The server takes the post first and the details after, so a
 * failed detail leaves the post in place and is reported by name.
 */

/** What the "New task" form holds. [status] is "todo" or "in_progress"; [due] is YYYY-MM-DD. */
data class NewTask(
    val title: String,
    val description: String = "",
    val status: String = "todo",
    /** `member:<id>` / `agent:<id>`. */
    val assignees: List<String> = emptyList(),
    val size: Int? = null,
    val due: String? = null,
    /** One of [WorkPriorities.all]. */
    val priority: String? = null,
) {
    /**
     * The post's words: the title as a bold first line (a card's title is its first line, without
     * the markdown), then the description under it.
     */
    val body: String
        get() {
            val head = "**" + title.trim().replace(Regex("\\s+"), " ") + "**"
            val more = description.trim()
            return if (more.isEmpty()) head else "$head\n\n$more"
        }
}

/** The post went up as [id]; [unsaved] names the details that did not save ("status", "assignees", "size", "due date"). */
data class TaskCreated(val id: String, val unsaved: List<String> = emptyList()) {
    val complete: Boolean get() = unsaved.isEmpty()
}

/**
 * Posts [task] into the channel [thread] names (`{"project": slug}`), then sets its details. A post
 * that fails throws, as any post does. A detail that fails is listed in [TaskCreated.unsaved] and the
 * rest are still tried. [sendKey] names the post, so a send repeated after a lost answer is stored once.
 */
@Throws(Exception::class)
suspend fun DashboardClient.createTask(
    thread: Map<String, String>,
    task: NewTask,
    attachments: List<Attachment> = emptyList(),
    sendKey: String? = null,
): TaskCreated {
    val id = sendMessage(thread, task.body, attachments, sendKey = sendKey).id
    val card = CardRef(CardKinds.Message, id)
    val unsaved = mutableListOf<String>()
    suspend fun detail(name: String, change: suspend () -> Unit) {
        try {
            change()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unsaved += name
        }
    }
    detail("status") { setCardStatus(card, task.status) }
    if (task.assignees.isNotEmpty()) detail("assignees") { assignCard(card, task.assignees, "set") }
    if (task.size != null || task.due != null || task.priority != null) {
        val names = listOfNotNull("size".takeIf { task.size != null }, "due date".takeIf { task.due != null }, "priority".takeIf { task.priority != null })
        detail(names.joinToString(" and ")) {
            changeWork(
                card,
                WorkChange(task.size != null, task.size, task.due != null, task.due, emptyList(), emptyList(), task.priority != null, task.priority),
            )
        }
    }
    return TaskCreated(id, unsaved)
}
