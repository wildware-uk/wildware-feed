package dev.wildware.agents

import kotlinx.coroutines.flow.StateFlow

/** Where one waiting file stands. */
sealed interface TransferState {
    /** Being copied into the outbox, before anything can be sent. */
    data object Preparing : TransferState

    /** Its turn has not come: another file is going up, or there is no signal yet. */
    data object Waiting : TransferState

    data object Running : TransferState

    /** The last try did not work, said in a word or two. Retry sends it now, unless [canRetry] is false. */
    data class Failed(val reason: String, val canRetry: Boolean = true) : TransferState
}

/** One file on its way up. [id] is the media id its stand-in has in the thread. */
data class FileTransfer(
    val id: String,
    val itemId: String,
    val index: Int,
    val name: String,
    val done: Long,
    /** The file's size, or 0 when an older app queued it without one. */
    val total: Long,
    val bytesPerSecond: Long,
    val secondsLeft: Long?,
    val state: TransferState,
    /** Cleared out of the transfers list; it still shows in its thread. */
    val dismissed: Boolean = false,
)

/** The owner's files on their way up. They belong to the whole app, not to any screen. */
interface Uploads {
    /** Oldest first. */
    val transfers: StateFlow<List<FileTransfer>>

    /**
     * Stops one file and takes it off its message. The message still goes with its words and other
     * files; with neither, or for a voice note, the whole message is dropped.
     */
    fun cancelUpload(id: String)

    /** Tries a failed one again now. */
    fun retryUpload(id: String)

    /** Takes failed ones off the transfers list. */
    fun clearFailed()
}
