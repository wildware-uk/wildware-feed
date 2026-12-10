package dev.wildware.agents

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Where the outbox keeps its list and the files waiting to go up. The app supplies a lasting one. */
interface OutboxStorage {
    fun load(): String
    fun save(text: String)
    fun writeFile(name: String, bytes: ByteArray)
    fun readFile(name: String): ByteArray?
    fun deleteFile(name: String)

    /** [name]'s contents to read a piece at a time, or null when it is gone. Files on disk override it so a big one is never read whole. */
    fun source(name: String): FileSource? = readFile(name)?.let(::BytesSource)

    /** Copies [source] in as [name]. Files on disk override it to copy a piece at a time ([copyTo]). */
    suspend fun copyIn(name: String, source: FileSource) = writeFile(name, source.readAll())

    /**
     * Reads the list, changes it and writes it back as one step. Where other processes share the
     * outbox (the iPhone's share sheet, Siri and alert buttons), this holds the file so none of their
     * writes is lost. Writing nothing when nothing changed keeps those processes from waking for it.
     */
    fun update(change: (String) -> String) {
        val before = load()
        val after = change(before)
        if (after != before) save(after)
    }
}

/** Keeps the outbox in memory: lost when the app closes. For tests and previews. */
class MemoryOutboxStorage : OutboxStorage {
    var text: String = ""
    val files = mutableMapOf<String, ByteArray>()

    /** Files kept as they were handed in, not read: big ones. */
    val sources = mutableMapOf<String, FileSource>()

    override fun load() = text
    override fun save(text: String) {
        this.text = text
    }
    override fun writeFile(name: String, bytes: ByteArray) {
        files[name] = bytes
    }
    override fun readFile(name: String) = files[name]
    override fun deleteFile(name: String) {
        files.remove(name)
        sources.remove(name)
    }
    override fun source(name: String): FileSource? = sources[name] ?: super.source(name)
    override suspend fun copyIn(name: String, source: FileSource) {
        if (source is BytesSource) writeFile(name, source.bytes) else sources[name] = source
    }
}

/**
 * Sends what the owner did, in order, surviving no signal and restarts. The rules (what goes next,
 * when to try again, when to give up) are [Outbox]'s, the same ones the iPhone app follows; this
 * runs them. Nothing is shown in the feed until the server has it: the live stream brings it back,
 * so the feed never disagrees with the server. [items] is the "waiting to send" list.
 */
class OutboxQueue @OptIn(ExperimentalTime::class) constructor(
    private val client: DashboardClient,
    private val storage: OutboxStorage,
    scope: CoroutineScope,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : Uploads {
    private val confined: CoroutineScope = confinedScope(scope)

    private val mutableItems = MutableStateFlow(Outbox.decode(runCatching { storage.load() }.getOrDefault("")))

    /** Everything not yet sent, given-up items included. [Outbox.waiting] and [Outbox.failed] split it. */
    val items: StateFlow<List<OutboxItem>> = mutableItems.asStateFlow()

    /**
     * Told about each item this queue sent, before it leaves [items]: the feed shows a reply from
     * here rather than from the live stream, so a dead stream can't hide it, and it never blinks
     * out between leaving the outbox and arriving in its thread.
     */
    var onSent: (suspend (OutboxItem, DeliveryResult) -> Unit)? = null

    private val mutableUploads = MutableStateFlow<Map<String, Float>>(emptyMap())

    /**
     * How far each item's files have gone up, 0 to 1, by item id, while it is being sent. Moves in
     * whole percents, so watching it redraws a hundred times at most.
     */
    val uploads: StateFlow<Map<String, Float>> = mutableUploads.asStateFlow()

    private val mutableTransfers = MutableStateFlow<List<FileTransfer>>(emptyList())

    /** Every waiting file, with how far it has got and how fast: [uploads], file by file. */
    override val transfers: StateFlow<List<FileTransfer>> = mutableTransfers.asStateFlow()

    /** Items whose files are still being copied in, and that copy. */
    private val copying = mutableMapOf<String, Job>()

    /** Transfers the owner cleared from the list. */
    private val dismissed = mutableSetOf<String>()

    /** The item going up: bytes of its files sent so far, and the speed of that. */
    private var live: Live? = null

    private class Live(val itemId: String) {
        /** What the sender last said, from whichever thread it was on; -1 before it says anything. */
        val reported = MutableStateFlow(-1L)
        var sent = 0L
        var bytesPerSecond = 0L
        var shownAt = Long.MIN_VALUE

        /** (when, bytes sent), over the last couple of seconds. */
        val samples = ArrayDeque<Pair<Long, Long>>()
    }

    init {
        publishTransfers()
    }

    private val kicks = Channel<Boolean>(Channel.CONFLATED)
    private var runner: Job? = null

    /** Starts sending, and keeps at it until [stop]. Things added before this wait. */
    fun start() {
        if (runner?.isActive == true) return
        runner = confined.launch {
            var ignoreBackoff = true
            while (true) {
                drain(ignoreBackoff)
                // Only the first item in each thread can go next, so only those set the wake-up.
                val heads = Outbox.waiting(mutableItems.value).distinctBy { it.threadKey }
                val wake = Outbox.nextWakeMillis(heads)
                val wait = wake?.let { maxOf(MinWaitMillis, it - clock()) } ?: Long.MAX_VALUE
                ignoreBackoff = withTimeoutOrNull(wait) { kicks.receive() } ?: false
            }
        }
    }

    fun stop() {
        runner?.cancel()
        runner = null
    }

    /**
     * Stops, and waits until nothing this queue started is still writing to its storage: before
     * what waits there is moved somewhere else (another team opening on the same device).
     */
    suspend fun stopAndSettle() {
        runner?.cancelAndJoin()
        runner = null
        // A file still being copied in finishes first: it is the owner's.
        confined.launch {}.join()
        copying.values.toList().forEach { it.join() }
        // Whatever was handed to the queue's own thread before now has run once this has.
        confined.launch {}.join()
    }

    /** Try now. [ignoreBackoff] when the odds changed: the network came back, or the owner opened the app. */
    fun kick(ignoreBackoff: Boolean = false) {
        kicks.trySend(ignoreBackoff)
    }

    /**
     * Adds an item, with its files, and sends it as soon as it can. It is listed at once; the files
     * are copied in before anything is sent, which for a big one takes a while.
     */
    fun add(item: OutboxItem, files: Map<String, FileSource> = emptyMap()) {
        confined.launch {
            if (files.isEmpty()) {
                update { it + item }
                kick()
                return@launch
            }
            // Claimed while copying, so neither this queue nor another process sends half a file.
            val copy = confined.launch(start = CoroutineStart.LAZY) {
                try {
                    coroutineScope {
                        val alive = launch {
                            while (true) {
                                delay(Outbox.ClaimMillis / 4)
                                update { Outbox.claim(it, item.id, clock()) }
                            }
                        }
                        // One the owner cancels meanwhile is no longer listed: not copied, or taken away again.
                        fun wanted(name: String) = mutableItems.value.any { kept -> kept.id == item.id && kept.files.any { it.name == name } }
                        files.forEach { (name, source) ->
                            if (!wanted(name)) return@forEach
                            try {
                                storage.copyIn(name, source)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Throwable) {
                                // Sending says it is missing: the owner sees which file and can take it off.
                            }
                            if (!wanted(name)) runCatching { storage.deleteFile(name) }
                        }
                        alive.cancel()
                    }
                    copying.remove(item.id)
                    update { items -> items.map { if (it.id == item.id) it.copy(claimedUntilMillis = 0) else it } }
                    publishTransfers()
                    kick()
                } finally {
                    // Taken out while it was copying: nothing of it stays behind.
                    if (copying.remove(item.id) != null || mutableItems.value.none { it.id == item.id }) {
                        files.keys.forEach { name -> runCatching { storage.deleteFile(name) } }
                    }
                }
            }
            copying[item.id] = copy
            update { it + item.copy(claimedUntilMillis = clock() + Outbox.ClaimMillis) }
            copy.start()
        }
    }

    fun retryNow(id: String) {
        confined.launch {
            // Its files are still coming in: it goes once they are.
            if (id in copying) return@launch
            dismissed.removeAll { it.startsWith("$DraftPrefix$id/") }
            update { Outbox.retryNow(it, id) }
            kick(ignoreBackoff = true)
        }
    }

    /**
     * Takes an item out without sending it, and its files with it. One going up now stops, and a
     * big file part way up is let go at the bucket.
     */
    fun remove(id: String) {
        confined.launch { takeOut(id) }
    }

    private val mutableCancelled = MutableStateFlow(emptySet<String>())

    /** Items taken out before they were sent: one gone from [items] and in here never went up. */
    val cancelled: StateFlow<Set<String>> = mutableCancelled

    private suspend fun takeOut(id: String) {
        mutableCancelled.value += id
        val uploads = mutableItems.value.firstOrNull { it.id == id }?.let(Outbox::uploadsOf).orEmpty()
        sending?.takeIf { it.first == id }?.second?.cancel()
        update { Outbox.remove(it, id) }
        copying[id]?.cancel()
        uploads.forEach { client.abortUpload(it.uploadUrl) }
    }

    override fun cancelUpload(id: String) {
        confined.launch {
            val transfer = mutableTransfers.value.firstOrNull { it.id == id } ?: return@launch
            val item = mutableItems.value.firstOrNull { it.id == transfer.itemId } ?: return@launch
            val file = item.files.getOrNull(transfer.index) ?: return@launch
            val nothingLeft = item.files.size == 1 && item.text.isNullOrBlank()
            // A voice note is its sound.
            if (nothingLeft || item.source == VoiceNote.Source) return@launch takeOut(item.id)
            val wasSending = sending?.takeIf { it.first == item.id }?.second
            wasSending?.cancel()
            update { items ->
                items.map { other ->
                    if (other.id != item.id) return@map other
                    other.copy(
                        files = other.files.filter { it.name != file.name },
                        claimedUntilMillis = if (wasSending != null) 0 else other.claimedUntilMillis,
                        nextAttemptAtMillis = 0,
                        gaveUp = false,
                        lastError = null,
                    )
                }
            }
            kick(ignoreBackoff = true)
            file.upload?.let { client.abortUpload(it.uploadUrl) }
        }
    }

    override fun retryUpload(id: String) {
        mutableTransfers.value.firstOrNull { it.id == id }?.let { retryNow(it.itemId) }
    }

    override fun clearFailed() {
        confined.launch {
            dismissed += mutableTransfers.value.filter { it.state is TransferState.Failed }.map { it.id }
            publishTransfers()
        }
    }

    /** Works the transfers out again from the list and what is going up. */
    private fun publishTransfers() {
        val now = clock()
        mutableTransfers.value = mutableItems.value.flatMap { item ->
            val going = live?.takeIf { it.itemId == item.id }
            // A held voice note has its own Undo.
            if (item.holdUntilMillis > now && going == null) return@flatMap emptyList()
            var before = 0L
            item.files.mapIndexed { i, file ->
                val id = "$DraftPrefix${item.id}/$i"
                val done = going?.let { (it.sent - before).coerceIn(0, file.bytes) } ?: 0
                val current = going != null && going.sent >= before && going.sent < before + file.bytes
                before += file.bytes
                val state = when {
                    item.id in copying -> TransferState.Preparing
                    current || (going != null && done == file.bytes) -> TransferState.Running
                    going != null -> TransferState.Waiting
                    item.gaveUp || item.lastError != null && item.claimedUntilMillis <= now -> failure(item, file)
                    else -> TransferState.Waiting
                }
                val speed = if (current) going!!.bytesPerSecond else 0
                FileTransfer(
                    id = id,
                    itemId = item.id,
                    index = i,
                    name = file.filename,
                    done = done,
                    total = file.bytes,
                    bytesPerSecond = speed,
                    secondsLeft = if (speed > 0) (file.bytes - done + speed - 1) / speed else null,
                    state = state,
                    dismissed = id in dismissed,
                )
            }
        }
    }

    private fun failure(item: OutboxItem, file: OutboxFile): TransferState.Failed {
        val error = item.lastError.orEmpty()
        return when {
            "too big" in error || "too large" in error -> TransferState.Failed("Too big")
            // Said only of the files that are gone, as when the app was closed while they were copied in.
            // Trying again can't bring one back, so it only offers to be taken off.
            "no longer on this device" in error && storage.source(file.name) == null -> TransferState.Failed("File missing", canRetry = false)
            "no longer on this device" in error -> TransferState.Failed("Didn't go up")
            item.gaveUp -> TransferState.Failed("Refused")
            else -> TransferState.Failed("Didn't go up")
        }
    }

    /** Notes bytes sent for [live], and works the speed out over the last couple of seconds. */
    private fun measure(going: Live, bytes: Long) {
        val now = clock()
        going.sent = bytes
        going.samples.addLast(now to bytes)
        while (going.samples.size > 2 && now - going.samples[1].first >= SpeedWindowMillis) going.samples.removeFirst()
        val (then, had) = going.samples.first()
        going.bytesPerSecond = if (now - then >= TickMillis) maxOf(0, bytes - had) * 1000 / (now - then) else 0
    }

    /** The item being sent now, and its send, so taking it out can stop it. */
    private var sending: Pair<String, Job>? = null

    /** Keeps a held voice note from going while the owner picks a word: [VoiceNote.PauseMillis] at most. */
    fun pauseVoice(id: String) {
        confined.launch {
            update { Outbox.holdVoice(it, id, clock() + VoiceNote.PauseMillis, clock()) }
            kick()
        }
    }

    /**
     * Ends a held voice note's wait now, so it goes at once, its words as they are: "Send now".
     * Only while it is still held, so a second tap, or one as the wait runs out, sends nothing more.
     */
    fun sendVoiceNow(id: String) {
        confined.launch {
            update { Outbox.holdVoice(it, id, clock(), clock()) }
            kick()
        }
    }

    /** Settles an unsure word in a held voice note, then gives it a fresh [VoiceNote.UndoMillis] before it goes. */
    fun chooseWord(id: String, index: Int, choice: String?) {
        confined.launch {
            update { Outbox.chooseWord(it, id, index, choice, clock(), VoiceNote.UndoMillis) }
            // The wait may now end sooner than the one the sender is sleeping on.
            kick()
        }
    }

    /** Reads the list again because another process changed it, and sends anything new. */
    fun reload() {
        confined.launch {
            runCatching { storage.load() }.onSuccess { mutableItems.value = Outbox.decode(it) }
            publishTransfers()
            kick()
        }
    }

    /**
     * Changes the list as stored, not as last seen: another process may have added to it since.
     * If the storage fails, the change still holds in memory, so the screen stays right.
     */
    private fun update(change: (List<OutboxItem>) -> List<OutboxItem>) {
        var before = mutableItems.value
        var after = before
        val stored = runCatching {
            storage.update { text ->
                before = Outbox.decode(text)
                after = change(before)
                if (after == before) text else Outbox.encode(after)
            }
        }
        if (stored.isFailure) {
            before = mutableItems.value
            after = change(before)
        }
        mutableItems.value = after
        publishTransfers()
        Outbox.orphanedFiles(before, after).forEach { runCatching { storage.deleteFile(it) } }
    }

    private suspend fun drain(ignoreBackoff: Boolean) {
        val tried = mutableListOf<String>()
        while (true) {
            // Picked and claimed in one held write, so no other process sends the same item meanwhile.
            var picked: OutboxItem? = null
            update { items ->
                // Still being copied in: not to be sent, even if its claim ran out while the app slept.
                val next = Outbox.next(items, clock(), ignoreBackoff, tried + copying.keys)
                picked = next
                if (next == null) items else Outbox.claim(items, next.id, clock())
            }
            val item = picked ?: return
            tried += item.id
            val result = try {
                send(item)
            } catch (missing: MissingFile) {
                DeliveryResult(DeliveryOutcome.GiveUp, message = "${missing.filename} is no longer on this device.")
            } finally {
                mutableUploads.update { it - item.id }
                live = null
                publishTransfers()
            }
            // Taken out while it was going: nothing more to note.
            result ?: continue
            if (result.isSent) {
                try {
                    onSent?.invoke(item, result)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // Showing it early is a nicety; the stream still brings it.
                }
            }
            update { Outbox.afterAttempt(it, item.id, result, clock()) }
        }
    }

    /** Sends [item]; null when the owner took it out meanwhile, which stopped it. */
    private suspend fun send(item: OutboxItem): DeliveryResult? = coroutineScope {
        val attachments = item.files.map { file ->
            val source = storage.source(file.name) ?: throw MissingFile(file.filename)
            Attachment(file.filename, file.mimeType, source)
        }
        val total = attachments.sumOf { it.size }
        val going = if (total > 0) Live(item.id).also { live = it } else null
        if (total > 0) {
            progress(item.id, 0f)
            publishTransfers()
        }
        // The numbers are worked out here, on the queue's own thread, whatever thread the bytes were counted on.
        val watcher = going?.let {
            launch {
                it.reported.filter { bytes -> bytes >= 0 }.collect { bytes ->
                    measure(it, bytes)
                    // Redrawn a few times a second at most.
                    if (it.shownAt == Long.MIN_VALUE || clock() - it.shownAt >= TickMillis || bytes >= total) {
                        it.shownAt = clock()
                        publishTransfers()
                    }
                }
            }
        }
        // The speed falls while nothing moves, so a stalled upload says so.
        val ticker = going?.let {
            launch {
                while (true) {
                    delay(TickMillis)
                    if (it.samples.isNotEmpty()) {
                        measure(it, it.sent)
                        publishTransfers()
                    }
                }
            }
        }
        val delivery = async {
            client.deliverQueued(
                item, attachments,
                going?.let {
                    { bytes ->
                        progress(item.id, bytes.toFloat() / total)
                        it.reported.value = bytes
                    }
                },
                // Where a big file stands, kept as it goes: a retry or a restart carries on from there.
                saved = { file -> update { Outbox.keepFile(it, item.id, file, clock()) } },
            )
        }
        sending = item.id to delivery
        try {
            delivery.await()
        } catch (cancelled: CancellationException) {
            // Stopped by [remove], not by this queue stopping.
            currentCoroutineContext().ensureActive()
            null
        } finally {
            watcher?.cancel()
            ticker?.cancel()
            sending = null
        }
    }

    /** Notes how far [id]'s files have gone, in whole percents. */
    private fun progress(id: String, fraction: Float) {
        val percent = (fraction.coerceIn(0f, 1f) * 100).toInt() / 100f
        mutableUploads.update { if (it[id] == percent) it else it + (id to percent) }
    }

    private class MissingFile(val filename: String) : Exception()

    private companion object {
        /** Never spin: even an item that looks due waits this long before the next pass. */
        const val MinWaitMillis = 1_000L

        /** How often a transfer's numbers are redrawn. */
        const val TickMillis = 250L
        const val SpeedWindowMillis = 2_000L
    }
}

/**
 * What the owner can do from the feed. Each call queues the change and returns its outbox id at
 * once; it goes up when there is signal. Files are copied into the outbox, so the caller may let go.
 */
@OptIn(ExperimentalTime::class, ExperimentalUuidApi::class)
class OwnerActions(
    private val outbox: OutboxQueue,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val newId: () -> String = { Uuid.random().toString() },
) {
    /** Writes a new post into a project's feed, wearing [tags] once it is up. */
    fun post(project: ProjectRef, text: String?, files: List<Attachment> = emptyList(), tags: List<OutboxTag> = emptyList(), voice: Voice? = null): String =
        queue(files) { id, stored ->
            Outbox.message(id, clock(), "To ${project.name}", mapOf("project" to project.slug), text, stored).copy(tags = tags).spokenAs(voice)
        }

    /** Posts and marks it as work, so an agent on the project picks it up. */
    fun ticket(project: ProjectRef, text: String): String = queue(emptyList()) { id, _ -> Outbox.ticket(id, clock(), project, text) }

    /**
     * Replies on a card: an update's thread, under a post, or in the talk about a question.
     * [answers] is the line in that thread this answers, shown as "answering <name>".
     */
    fun reply(card: CardRef, text: String?, answers: String? = null, files: List<Attachment> = emptyList(), label: String = "Reply", voice: Voice? = null): String {
        val thread = when (card.kind) {
            CardKinds.Update -> mapOf("update" to card.id)
            CardKinds.Message -> mapOf("replyTo" to card.id)
            CardKinds.Request -> mapOf("request" to card.id)
            CardKinds.Task -> mapOf("task" to card.id)
            else -> throw IllegalArgumentException("Can't reply on a ${card.kind}.")
        }
        return queue(files) { id, stored -> Outbox.reply(id, clock(), label, thread, text, answers, stored).spokenAs(voice) }
    }

    /**
     * A voice note: sent marked as one, after [holdMillis] for an Undo (0: at once, as reviewed
     * before sending). [words] are the ones the phone wasn't sure of, offered while it waits.
     */
    data class Voice(val holdMillis: Long = 0, val words: List<VoiceWord> = emptyList())

    private fun OutboxItem.spokenAs(voice: Voice?): OutboxItem =
        if (voice == null) this else Outbox.spoken(this, clock(), voice.holdMillis).copy(words = voice.words.takeIf { voice.holdMillis > 0 }.orEmpty())

    /**
     * Answers a question with [value] exactly as the server takes it: a string, a boolean, a list of
     * strings, or `{action, text}` for a form. The server checks it against the question.
     */
    fun answer(request: RequestView, agentName: String, value: JsonElement): String =
        queue(emptyList()) { id, _ -> Outbox.requestAnswer(id, clock(), agentName, request.id, value, request.editedAt) }

    /** Lets the agent go without an answer: it hears "cancelled". */
    fun dismiss(request: RequestView, agentName: String): String =
        queue(emptyList()) { id, _ -> Outbox.dismiss(id, clock(), agentName, request.id) }

    /** Puts an emoji on a card, or takes it off: pass whether the owner's reaction is there now as [on]'s opposite. */
    fun react(card: CardRef, emoji: String, on: Boolean): String = queue(emptyList()) { id, _ -> Outbox.react(id, clock(), card, emoji, on) }

    /** Taps an emoji: on if the owner hasn't used it on this card, off if they have. */
    fun toggleReaction(card: CardRef, emoji: String, current: List<ReactionView>): String =
        react(card, emoji, on = current.none { it.isOwner && it.emoji == emoji })

    /** Marks a card as work, moves it along, or with a null [status] takes it off the work list. */
    fun setStatus(card: CardRef, status: String?): String = queue(emptyList()) { id, _ -> Outbox.status(id, clock(), card, status) }

    /** Changes the words of the owner's own message. */
    fun edit(card: CardRef, text: String): String = queue(emptyList()) { id, _ -> Outbox.edit(id, clock(), card, text) }

    /** Deletes a message (a post takes its replies with it) or an update. */
    fun delete(card: CardRef): String = queue(emptyList()) { id, _ -> Outbox.delete(id, clock(), card) }

    /** Puts a tag on a card or takes it off; with [create], [tag] is a new word to make on the way. */
    fun tag(card: CardRef, tag: String, on: Boolean, create: Boolean = false): String =
        queue(emptyList()) { id, _ -> Outbox.tag(id, clock(), card, tag, on, create) }
    /** Sets a field on a card by name, or takes it off when [value] is null. */
    fun setField(card: CardRef, name: String, value: String?): String =
        queue(emptyList()) { id, _ -> Outbox.field(id, clock(), card, name, value) }

    /** Pins a card above the feed, or unpins it. */
    fun pin(card: CardRef, pinned: Boolean): String = queue(emptyList()) { id, _ -> Outbox.pin(id, clock(), card, pinned) }

    private fun queue(files: List<Attachment>, build: (String, List<OutboxFile>) -> OutboxItem): String {
        val id = newId()
        val stored = files.map { OutboxFile("$id-${newId()}", it.filename, it.mimeType, bytes = it.source.size) to it.source }
        val item = build(id, stored.map { it.first })
        outbox.add(item, stored.associate { (file, source) -> file.name to source })
        return id
    }
}
