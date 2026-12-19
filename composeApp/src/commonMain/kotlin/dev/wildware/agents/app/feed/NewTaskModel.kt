package dev.wildware.agents.app.feed

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.wildware.agents.NewTask
import dev.wildware.agents.TaskCreated
import kotlinx.datetime.LocalDate
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * The "New task" form (NewTaskModal.kt): its fields, whether it can be created, and what to say
 * when it can't be, all apart from how it looks. [channel] is the slug of the channel it posts into.
 */
@Stable
class NewTaskModel @OptIn(ExperimentalUuidApi::class) constructor(
    val channel: String,
    val channelName: String,
    /** Names the post, so a send that goes again after a lost answer is stored once. */
    private val sendKey: String = "task-" + Uuid.random().toString(),
) {
    val title = TextFieldState()
    val description = TextFieldState()
    val files = mutableStateListOf<PendingFile>()
    val due = TextFieldState()
    val assignees = mutableStateListOf<String>()

    /** "todo" or "in_progress". */
    var status by mutableStateOf("todo")
    var size by mutableStateOf<Int?>(null)

    /** One of [WorkPriorities.all], or null for none. */
    var priority by mutableStateOf<String?>(null)

    var creating by mutableStateOf(false)
        private set

    /** Said in the form: a post that failed, or a task that is up but missing some details. */
    var error by mutableStateOf<String?>(null)
        private set

    /** The task is posted (some detail may not have saved): Create is done, the form only closes. */
    var posted by mutableStateOf(false)
        private set

    /** Choosing who it is for, in a picker over the form. */
    var picking by mutableStateOf(false)

    /** Asking "Discard task?" before closing. */
    var confirmingDiscard by mutableStateOf(false)

    /** The due date as written: null when empty, or not a date. */
    val dueDate: String?
        get() = due.text.toString().trim().takeIf { it.isNotEmpty() && runCatching { LocalDate.parse(it) }.isSuccess }

    /** Written, but not as YYYY-MM-DD. */
    val dueInvalid: Boolean
        get() = due.text.toString().trim().let { it.isNotEmpty() && dueDate == null }

    val canCreate: Boolean
        get() = !creating && !posted && title.text.isNotBlank() && !dueInvalid

    /** Something is written, so closing asks first. */
    val dirty: Boolean
        get() = !posted && (title.text.isNotEmpty() || description.text.isNotEmpty())

    fun task() = NewTask(
        title = title.text.toString(),
        description = description.text.toString(),
        status = status,
        assignees = assignees.toList(),
        size = size,
        due = dueDate,
        priority = priority,
    )

    /**
     * Posts the task through [send], which calls its last argument with the result. Done and well
     * closes through [onDone]; a task posted without all its details stays open and says so, so
     * nothing is lost quietly; a post that failed keeps every word.
     */
    fun create(send: (NewTask, List<PendingFile>, String, (Result<TaskCreated>) -> Unit) -> Unit, onDone: () -> Unit) {
        if (!canCreate) return
        creating = true
        error = null
        send(task(), files.toList(), sendKey) { result ->
            creating = false
            result.fold(
                onSuccess = { made ->
                    if (made.complete) {
                        posted = true
                        onDone()
                    } else {
                        posted = true
                        error = "The task was posted, but its ${made.unsaved.joinToString(", ")} didn't save. Set them on the card."
                    }
                },
                onFailure = { error = "The task wasn't posted: ${it.message ?: "something went wrong"}. What you wrote is still here." },
            )
        }
    }
}
