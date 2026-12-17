package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Ulid
import dev.wildware.feed.server.db.Viewer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import dev.wildware.feed.server.http.Wire
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Messages: posting, threading, editing, unsending, and an agent reading what is new
 * (spec/02 §4, §7.6-7.7, spec/05 §7.22, §7.24-7.26; TS `src/domain/messages.ts`).
 */
class Messages(private val feed: Feed) {
    private val db get() = feed.db
    private val subscriptions get() = Subscriptions(feed.db, feed.clock)
    private val cardRefs get() = CardRefs(feed.db, feed.clock)
    private val cardSecrets get() = CardSecrets(feed.db, feed.clock)

    /** Optional keys are null when left out; an empty string is still "given" where the TS checks `!= null`. */
    class Post(
        val author: String,
        val body: String,
        val project: String? = null,
        val updateId: String? = null,
        val replyTo: String? = null,
        val answers: String? = null,
        val requestId: String? = null,
        val mediaIds: List<String>? = null,
        val embeds: List<FeedAttachments.EmbedInput>? = null,
        val apps: List<FeedAttachments.AppInput>? = null,
        /** Which person, for a `human` author (migration 055); the founder when left out. */
        val userId: String? = null,
        /** Other cards this one points at (migration 056). */
        val refs: List<CardRef>? = null,
        /** Blocks drawn on the message (migration 057); only an agent's. */
        val blocks: List<kotlinx.serialization.json.JsonElement>? = null,
        /** Names of secrets the agent attaches (migration 066); people open them in place. Never values. */
        val secrets: List<String>? = null,
        /**
         * The app's own name for this send, the same on every try (migration 061). A second post with
         * it, by the same person, gets the first message back instead of making a copy.
         */
        val sendKey: String? = null,
        /** How a person wrote it (migration 065): [VOICE] for a voice note, null when typed. */
        val source: String? = null,
        /**
         * Treat the same words from the same person in the same thread, within [REPEAT_WINDOW_MS], as one
         * send tried again, when the earlier copy came with no key (apps from before send keys). Only the
         * owner's own HTTP posts ask for it.
         */
        val guardRepeats: Boolean = false,
        /**
         * The server's own line saying who assigned or unassigned whom (migration 074): stored with
         * source [ASSIGNMENT], which no client can set.
         */
        val assignment: Boolean = false,
        /** The server's line saying assigned work moved (migration 074): source [STATUS_LINE]. */
        val statusLine: Boolean = false,
        /** A server line that names an agent without making anyone follow the thread (playback notes, migration 092). */
        val noFollow: Boolean = false,
        /** A line from GitHub about a linked PR (migration 080): author and source [GITHUB]. */
        val github: Boolean = false,
        /** The server's line saying who started or stopped following the thread: source [FOLLOW]. */
        val followLine: Boolean = false,
        /** An agent's line saying it handed the thread to another agent: source [HANDOFF]. */
        val handoff: Boolean = false,
        /** Quick-reply buttons an agent offers (migration 081, docs/QUICK_REPLIES.md): at most 4 labels. */
        val buttons: kotlinx.serialization.json.JsonElement? = null,
        /** A small form an agent offers instead (migration 081): request_input's form fields. */
        val fields: kotlinx.serialization.json.JsonElement? = null,
        /** A person's quick reply (set by [QuickReplies.answer] only): the message it answers. */
        val replyFor: String? = null,
        /** What that person chose, `{ button, values? }`. */
        val replyValue: kotlinx.serialization.json.JsonObject? = null,
    )

    class Page(val messages: List<MessageRow>, val cursor: String, val unread: Long, val markedRead: Boolean)

    class Quoted(val id: String, val author: String, val body: String, val truncated: Boolean, val userId: String? = null)

    /** A message in a channel this work's viewer can't read answers as missing (spec/15). */
    fun find(id: String): MessageRow? =
        db.one("SELECT ${Rows.MESSAGE} FROM messages WHERE team_id = :team AND id = ?", id) { MessageRow(Rows.message(it)) }?.takeIf { feed.access.visible(it.projectId) }

    private fun agentExists(id: String) = db.one("SELECT id FROM agents WHERE team_id = :team AND id = ?", id) { it.getString(1) } != null

    /** `assertAuthor`: an agent author must exist. */
    private fun checkAuthor(author: String) {
        if (author == HUMAN) return
        if (author == GITHUB) return
        val agentId = author.removePrefix(AGENT_PREFIX)
        if (!agentExists(agentId)) throw notFound("no such agent: $agentId")
    }

    fun post(input: Post): MessageRow = feed.op {
        val body = requiredText(input.body, "body", BODY_MAX)
        checkAuthor(input.author)
        val author = input.author
        val person = if (author == HUMAN) input.userId ?: People.FOUNDER else null
        val sendKey = input.sendKey?.takeIf { person != null }
        if (input.source != null && input.source !in SOURCES) throw invalid("source must be \"$VOICE\" or left out")
        if (input.source != null && person == null) throw invalid("only a person's message has a source")
        val source = when {
            input.assignment -> ASSIGNMENT
            input.statusLine -> STATUS_LINE
            input.github -> GITHUB
            input.followLine -> FOLLOW
            input.handoff -> HANDOFF
            else -> input.source
        }
        // A send tried again (its answer was lost on the way back): the first message, not a copy.
        sentAlready(person, sendKey)?.let { return@op it }

        val answered = if (!input.answers.isNullOrEmpty()) find(input.answers) else null
        if (!input.answers.isNullOrEmpty() && (answered == null || answered.deletedAt != null)) {
            throw notFound("no such message: ${input.answers}")
        }
        if (input.replyTo != null && input.updateId != null) {
            throw invalid("a reply answers a message, or hangs off an update, not both")
        }
        val requestId = input.requestId ?: answered?.requestId
        if (input.requestId != null && (input.updateId != null || input.replyTo != null)) {
            throw invalid("a message belongs to a request`s discussion, or to a card, not both")
        }
        val requestProject: Pair<Boolean, String?>? = requestId?.let { id ->
            db.one("SELECT project_id FROM approvals WHERE team_id = :team AND id = ?", id) { true to it.getString(1) }
                ?: throw notFound("no such request: $id")
        }
        val request = requestProject != null

        val named = input.replyTo
        val target = named?.let { find(it) ?: throw notFound("no such message: $it") }

        val updateId = if (request) null else input.updateId ?: answered?.updateId ?: target?.updateId
        val inThread = target != null && target.updateId != null
        val parent = when {
            inThread -> null
            target?.replyTo != null -> find(target.replyTo!!)
            else -> target
        }
        val anchor = parent?.id ?: if (answered != null && !inThread) {
            answered.replyTo ?: if (answered.updateId == null) answered.id else null
        } else {
            null
        }

        val namedProject = if (!input.project.isNullOrEmpty()) feed.projects.resolve(input.project).id else null
        val anchored = when {
            request -> requestProject!!.second
            parent != null -> parent.projectId
            else -> anchorProject(updateId) ?: answered?.projectId
        }
        if (anchored != null && namedProject != null && anchored != namedProject) {
            // A card in a channel the author can't read is missing, not "elsewhere" (spec/15).
            feed.access.requireRead(anchored) { notFound("no such project: ${input.updateId ?: input.replyTo ?: input.project ?: ""}") }
            throw invalid("that update, task or message belongs to a different project")
        }
        val projectId = anchored ?: namedProject
        // Posting needs Post on the channel (spec/15); one the author can't read is missing.
        feed.access.requirePost(projectId) { notFound(if (requestId != null) "no such request: $requestId" else "no such project: ${input.project ?: input.updateId ?: input.replyTo ?: ""}") }

        if (answered != null && !sameThread(answered, updateId, anchor, requestId)) {
            throw invalid("that message is in a different thread")
        }
        val answersId = answered?.id ?: if (inThread) target?.id else null

        // A send tried again with no key: the owner's app from before send keys, or an agent's MCP client resending
        // when the server was slow to answer. Checked before the attachments, which the first copy already holds.
        val agentPost = author.startsWith(AGENT_PREFIX) && input.embeds.isNullOrEmpty() && input.apps.isNullOrEmpty() &&
            input.refs.isNullOrEmpty() && input.blocks.isNullOrEmpty() && input.secrets.isNullOrEmpty() && input.buttons == null && input.fields == null
        if ((input.guardRepeats && person != null) || agentPost) {
            repeatOf(author, person, body, projectId, updateId, if (request) null else anchor, requestId, input.mediaIds.orEmpty())?.let { first ->
                // Give the old copy this send's key, so the next try of it is caught by the key alone.
                if (sendKey != null) db.update("UPDATE messages SET send_key = ? WHERE team_id = :team AND id = ? AND send_key IS NULL", sendKey, first.id)
                return@op first
            }
        }

        val mediaIds = if (input.mediaIds.isNullOrEmpty()) emptyList() else FeedAttachments.assertAttachableToMessage(db, input.mediaIds, author)
        val embeds = if (input.embeds.isNullOrEmpty()) emptyList() else FeedAttachments.checkedEmbeds(db, input.embeds)
        val apps = if (input.apps.isNullOrEmpty()) emptyList() else FeedAttachments.checkedApps(db, input.apps)
        val refs = cardRefs.check(author, input.refs)
        val blocks = feed.blocks.check(input.blocks, if (author.startsWith(AGENT_PREFIX)) author.removePrefix(AGENT_PREFIX) else null)
        val secrets = cardSecrets.check(if (author.startsWith(AGENT_PREFIX)) author.removePrefix(AGENT_PREFIX) else null, input.secrets)
        val replies = QuickReplies.check(input.buttons, input.fields)
        if (replies != null && !author.startsWith(AGENT_PREFIX)) throw invalid("only an agent's message carries quick replies")
        if (input.replyFor != null && person == null) throw invalid("only a person answers quick replies")

        val id = Ulid.next()
        val inserted = db.update(
            "INSERT INTO messages (team_id, id, project_id, update_id, task_id, author, body, created_at, reply_to, answers, request_id, user_id, send_key, source, " +
                "replies, reply_for, reply_value) VALUES (:team, ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
            id, projectId, updateId, author, body, feed.now(), if (request) null else anchor, answersId, requestId, person, sendKey, source,
            replies?.let(Wire::encode), input.replyFor, input.replyValue?.let(Wire::encode),
        )
        // Two tries of one send arrived together and the other got there first; or, for a quick reply,
        // the same person answered from somewhere else a moment ago (one answer each, by index).
        if (inserted == 0) {
            return@op sentAlready(person, sendKey) ?: if (input.replyFor != null) throw conflict(QuickReplies.ANSWERED) else throw IllegalStateException("message $id was not stored")
        }
        val message = find(id)!!
        // A reply lifts its update card up the feed (migration 090).
        message.updateId?.let { CardActivity.refresh(db, it) }
        val mentioned = Mentions.record(db, message.id, message.body, message.author, feed.now())
        if (!input.noFollow) followLines(message, mentioned)

        val agentId = if (author.startsWith(AGENT_PREFIX)) author.removePrefix(AGENT_PREFIX).ifEmpty { null } else null
        if (mediaIds.isNotEmpty()) FeedAttachments.attachMedia(db, mediaIds, "message_id", id, "author", author)
        if (embeds.isNotEmpty()) FeedAttachments.attachEmbeds(db, embeds, "message_id", id, agentId, author, feed.now())
        if (apps.isNotEmpty()) FeedAttachments.attachApps(db, apps, CardRef("message", id), agentId, author, feed.now())
        if (refs.isNotEmpty()) cardRefs.set(CardRef("message", id), refs)
        if (blocks.isNotEmpty()) feed.blocks.attach(CardRef("message", id), blocks)
        if (secrets.isNotEmpty()) cardSecrets.attach(CardRef("message", id), agentId!!, secrets)
        if (mediaIds.isNotEmpty()) feed.playbackNotes.checkAll(mediaIds)

        feed.publish("message.created", buildJsonObject {
            put("messageId", message.id)
            put("projectId", message.projectId)
            put("author", message.author)
            threadKeys(message)
            message.json["userId"]?.let { put("userId", it) }
        })
        // After message.created: a hand-over or a first reply may change who answers the thread.
        ResponderEvents(feed).afterPost(message, mentioned)
        message
    }

    /**
     * The message [person] already sent under [sendKey], or null when there is none. It comes back as it
     * is now, edited or unsent: the retry is the same send, so it never undoes what happened since.
     */
    private fun sentAlready(person: String?, sendKey: String?): MessageRow? {
        if (person == null || sendKey == null) return null
        return db.one(
            "SELECT ${Rows.MESSAGE} FROM messages WHERE team_id = :team AND user_id = ? AND send_key = ?", person, sendKey,
        ) { MessageRow(Rows.message(it)) }
    }

    /**
     * The same words, with the same media, that [author] (and [person], for the owner's side) sent into
     * this thread a moment ago with no send key: a send tried again after its answer was lost. The
     * owner's unsent copies count, so a send already taken back doesn't come back.
     */
    private fun repeatOf(
        author: String, person: String?, body: String, projectId: String?, updateId: String?, replyTo: String?, requestId: String?, mediaIds: List<String>,
    ): MessageRow? {
        val first = db.one(
            "SELECT ${Rows.MESSAGE} FROM messages WHERE team_id = :team AND coalesce(user_id, '') = ? AND author = ? AND send_key IS NULL AND body = ? " +
                "AND created_at >= ? AND coalesce(project_id, '') = ? AND coalesce(update_id, '') = ? AND coalesce(reply_to, '') = ? " +
                "AND coalesce(request_id, '') = ?" +
                // An agent that unsent its own post and says it again means it; the owner's unsent copy stays unsent.
                (if (person == null) " AND deleted_at IS NULL" else "") + " ORDER BY seq DESC LIMIT 1",
            person.orEmpty(), author, body, feed.now() - REPEAT_WINDOW_MS, projectId.orEmpty(), updateId.orEmpty(), replyTo.orEmpty(), requestId.orEmpty(),
        ) { MessageRow(Rows.message(it)) } ?: return null
        val held = db.query("SELECT id FROM media WHERE team_id = :team AND message_id = ?", first.id) { it.getString(1) }
        return first.takeIf { held.sorted() == mediaIds.distinct().sorted() }
    }

    /**
     * Who follows the thread now that [message] is posted or edited. The server's own follow lines
     * follow nobody. An agent that is newly following because it was @mentioned gets a line saying
     * so (an author following its own thread is not news, and the server's own lines name no one).
     */
    private fun followLines(message: MessageRow, mentioned: List<String>) {
        if (message.source == FOLLOW) return
        val system = message.source in SYSTEM_SOURCES
        val agents = ArrayList<String>()
        // A status line only tells those it names: it never makes them follow (the agent that handed the
        // work on, or made it for someone else, must not follow it again when it moves).
        val follows = if (message.source == STATUS_LINE || message.source == HANDOFF) emptyList() else mentioned
        followed(subscriptions.afterPost(message, follows, Mentions.mentionedPeople(db, message.body)) { if (!system) agents += it })
        if (agents.isNotEmpty()) feed.threadFollowers.mentioned(message, agents)
    }

    /** `subscriptions.updated` for each person who now follows a thread, so their apps catch up. */
    private fun followed(people: List<String>) {
        for (id in people) feed.publish("subscriptions.updated", People.followsChanged(db, id))
    }

    /**
     * Only the author may edit a live message; its mentions are worked out again. [refs], when
     * given, become the cards it points at; an empty list takes them all off. For a `human` one the
     * author is the [person] who wrote it ([person] null: the founder), never another of the team,
     * whatever their role.
     */
    fun edit(messageId: String, by: String, body: String, refs: List<CardRef>? = null, person: People.Person? = null): MessageRow = feed.op {
        val message = find(messageId)
        if (message == null || message.deletedAt != null) throw notFound("no such message: $messageId")
        checkAuthor(by)
        if (by != message.author) throw invalid("that message was posted by somebody else")
        if (by == HUMAN && (message.userId ?: People.FOUNDER) != (person?.id ?: People.FOUNDER)) {
            throw forbidden("only the person who wrote a message can edit it")
        }
        feed.access.requirePost(message.projectId) { notFound("no such message: $messageId") }
        val clean = requiredText(body, "body", BODY_MAX)
        val card = CardRef("message", message.id)
        val newRefs = refs?.let { cardRefs.check(by, it, self = card, kept = cardRefs.on(card)) }
        db.update("UPDATE messages SET body = ?, edited_at = ? WHERE team_id = :team AND id = ? AND deleted_at IS NULL", clean, feed.now(), message.id)
        // The person's own words on a voice note an agent fixed settle it: Decline and Edit go.
        message.transcriptFix?.takeIf { it.state() == FIX_AGENT }?.let { fix ->
            val mine = buildJsonObject { for ((k, v) in fix) put(k, v); put("state", FIX_OWNER) }
            db.update("UPDATE messages SET transcript_fix = ? WHERE team_id = :team AND id = ?", Wire.encode(mine), message.id)
        }
        if (newRefs != null) cardRefs.set(card, newRefs)
        val saved = find(message.id)!!
        followLines(saved, Mentions.record(db, saved.id, saved.body, saved.author, feed.now()))
        feed.publish("message.updated", buildJsonObject {
            put("messageId", saved.id)
            put("projectId", saved.projectId)
            put("author", saved.author)
            threadKeys(saved)
        })
        saved
    }

    /**
     * An agent fixes what a voice note's transcript got wrong (`fix_transcript`, migration 087). Only a
     * live voice note a person wrote, that reached [agentId] (the rule agents read it by). The body
     * becomes [text], so everyone who reads the body sees the fix; the transcript as first heard is kept
     * once, and a second fix replaces the first. Nothing waits on the owner: no answer means accepted.
     * Once the owner has edited it themselves, it is theirs and stays as they wrote it.
     */
    fun fixTranscript(messageId: String, agentId: String, text: String): MessageRow = feed.op {
        val message = find(messageId)?.takeIf { it.deletedAt == null } ?: throw notFound("no such message: $messageId")
        // The stored fix as it was when the note was read: the guarded write below must find it unchanged.
        val readFix = rawFix(message.id)
        if (!feed.mayReadCard(agentId, CardRef("message", message.id))) throw notFound("no such message: $messageId")
        feed.access.requirePost(message.projectId) { notFound("no such message: $messageId") }
        if (message.source != VOICE || message.author != HUMAN) throw invalid("only a voice note can be fixed")
        val clean = requiredText(text, "text", BODY_MAX)
        val before = message.transcriptFix
        when (before?.state()) {
            FIX_OWNER -> throw invalid("your owner edited this voice note themselves, so it stays as they wrote it")
            FIX_DECLINED -> throw invalid("the owner declined a fix to this note")
        }
        if (message.editedAt != null) throw invalid("your owner edited this voice note themselves, so it stays as they wrote it")
        val name = db.one("SELECT name FROM agents WHERE team_id = :team AND id = ?", agentId) { it.getString(1) } ?: throw notFound("no such agent: $agentId")
        val original = before?.get("original")?.jsonPrimitive?.contentOrNull ?: message.body
        val fix = buildJsonObject {
            put("original", original)
            put("by", agentId)
            put("byName", name)
            put("at", feed.now())
            put("state", FIX_AGENT)
        }
        // Only if nothing moved since it was read: an owner's edit or decline in between wins.
        val changed = db.update(
            "UPDATE messages SET body = ?, transcript_fix = ? WHERE team_id = :team AND id = ? AND deleted_at IS NULL " +
                "AND body = ? AND edited_at IS NULL AND COALESCE(transcript_fix, '') = ?",
            clean, Wire.encode(fix), message.id, message.body, readFix,
        )
        if (changed == 0) throw invalid("that voice note changed while you were fixing it; read it again")
        fixed(message.id)
    }

    /** Whether the voice note [id] was fixed, declined, or edited by a person: agents are no longer told to fix it. */
    fun isSettled(id: String): Boolean =
        db.one("SELECT transcript_fix IS NOT NULL OR edited_at IS NOT NULL FROM messages WHERE team_id = :team AND id = ?", id) { it.getBoolean(1) } ?: false

    private fun JsonObject.state(): String? = get("state")?.jsonPrimitive?.contentOrNull

    /** The stored fix exactly as written, for a guarded update. */
    private fun rawFix(id: String): String =
        db.one("SELECT transcript_fix FROM messages WHERE team_id = :team AND id = ?", id) { it.getString(1) } ?: ""

    /**
     * The owner declines an agent's fix ([edit] false): the transcript as first heard comes back and the
     * fix is cleared. Or edits the words themselves ([edit] true, [text] given): they become the body, marked
     * as the owner's. Either way the agent that fixed it hears of it in a line only it reaches. [person]
     * must be who spoke the note, or an owner or admin.
     */
    fun answerFix(messageId: String, person: People.Person, edit: Boolean, text: String? = null): MessageRow = feed.op {
        val message = find(messageId)?.takeIf { it.deletedAt == null } ?: throw notFound("no such message: $messageId")
        feed.access.requirePost(message.projectId) { notFound("no such message: $messageId") }
        val speaker = (message.userId ?: People.FOUNDER) == person.id
        if (edit) {
            if (!speaker) throw forbidden("only the person who spoke a voice note can edit it")
        } else if (!speaker && person.role.rank < People.Role.ADMIN.rank) {
            throw forbidden("only who spoke a voice note, or an owner or an admin, can decline a fix to it")
        }
        val fix = message.transcriptFix?.takeIf { it.state() == FIX_AGENT }
            ?: throw conflict("that voice note has no fix waiting for an answer")
        val original = fix["original"]!!.jsonPrimitive.content
        val agentId = fix["by"]!!.jsonPrimitive.content
        val raw = rawFix(message.id)
        val changed = if (edit) {
            val clean = requiredText(text.orEmpty(), "text", BODY_MAX)
            val mine = buildJsonObject {
                for ((k, v) in fix) put(k, v)
                put("state", FIX_OWNER)
                put("at", feed.now())
            }
            db.update(
                "UPDATE messages SET body = ?, transcript_fix = ? WHERE team_id = :team AND id = ? AND deleted_at IS NULL AND COALESCE(transcript_fix, '') = ?",
                clean, Wire.encode(mine), message.id, raw,
            )
        } else {
            // Kept, marked declined, so no agent fixes this note again.
            val declined = buildJsonObject {
                for ((k, v) in fix) put(k, v)
                put("state", FIX_DECLINED)
                put("at", feed.now())
            }
            db.update(
                "UPDATE messages SET body = ?, transcript_fix = ? WHERE team_id = :team AND id = ? AND deleted_at IS NULL AND COALESCE(transcript_fix, '') = ?",
                original, Wire.encode(declined), message.id, raw,
            )
        }
        if (changed == 0) throw conflict("that voice note has no fix waiting for an answer")
        val saved = fixed(message.id)
        // The person's words may name someone: worked out as an edit does. An agent's fix never does.
        followLines(saved, Mentions.record(db, saved.id, saved.body, saved.author, feed.now()))
        fixLine(saved, person, agentId, edit)
        saved
    }

    /** Tells apps (message.updated) that the message's words changed, and hands back the row. */
    private fun fixed(messageId: String): MessageRow {
        val saved = find(messageId)!!
        feed.publish("message.updated", buildJsonObject {
            put("messageId", saved.id)
            put("projectId", saved.projectId)
            put("author", saved.author)
            threadKeys(saved)
        })
        return saved
    }

    /**
     * The line in the thread that tells the agent its fix was declined or replaced. It names only that
     * agent, as the lines about assigned work do ([STATUS_LINE]), so nobody else hears it, and it rings no bell.
     */
    private fun fixLine(message: MessageRow, person: People.Person, agentId: String, edit: Boolean) {
        val name = db.one("SELECT name FROM agents WHERE team_id = :team AND id = ? AND revoked_at IS NULL", agentId) { it.getString(1) } ?: return
        val thread = Subscriptions.threadOf(message) ?: return
        fun cut(s: String) = Assignees.quiet(if (s.length > LINE_QUOTE) s.take(LINE_QUOTE - 1) + "…" else s)
        val body = if (edit) {
            "edited the words of a voice note you fixed\n\n@$name: your owner wrote their own text, so it stays as they wrote it. " +
                "It now reads: \"${cut(message.body)}\" (message ${message.id}). Carry on from that."
        } else {
            "declined the fix to a voice note\n\n@$name: your owner declined your fix, so the voice note is back to what was heard: " +
                "\"${cut(message.body)}\" (message ${message.id}). Carry on from that, or ask them if it is unclear."
        }
        runCatching {
            Viewer.system {
                post(
                    Post(
                        author = HUMAN,
                        body = body,
                        updateId = if (thread.kind == "update") thread.id else null,
                        replyTo = if (thread.kind == "message") thread.id else null,
                        requestId = if (thread.kind == "request") thread.id else null,
                        userId = person.id,
                        statusLine = true,
                    ),
                )
            }
        }
    }

    /**
     * Delete, for real (docs/DELETES.md): its words and everything on it are wiped ([Wipe]), and only
     * a tombstone row stays. An agent may unsend only its own; a person their own, and an owner or admin
     * anything ([person] null: the founder, as the one owner always could). A feed post takes its
     * live replies with it. Already deleted is a quiet success, but only for someone who could have
     * deleted it: nobody else learns what an unsent message said.
     */
    fun delete(messageId: String, by: String, person: People.Person? = null): MessageRow = feed.op {
        val message = find(messageId) ?: throw notFound("no such message: $messageId")
        checkAuthor(by)
        if (by != HUMAN && by != message.author) throw invalid("that message was posted by somebody else")
        if (by == HUMAN && person != null && person.role.rank < People.Role.ADMIN.rank && message.userId != person.id) {
            throw forbidden("only an owner or an admin can unsend someone else's message")
        }
        if (message.deletedAt != null) return@op message
        feed.access.requirePost(message.projectId) { notFound("no such message: $messageId") }
        val at = feed.now()
        val replies = if (message.replyTo == null) {
            db.query("SELECT id FROM messages WHERE team_id = :team AND reply_to = ? AND deleted_at IS NULL ORDER BY seq ASC", message.id) { it.getString(1) }
        } else {
            emptyList()
        }
        val followLines = if (replies.isEmpty()) 0 else
            db.query("SELECT count(*) FROM messages WHERE team_id = :team AND reply_to = ? AND deleted_at IS NULL AND source = ?", message.id, FOLLOW) { it.getInt(1) }.single()
        val leaving = feed.work.leaving(CardRef("message", message.id))
        for (id in listOf(message.id) + replies) {
            db.update("UPDATE messages SET deleted_at = ? WHERE team_id = :team AND id = ? AND deleted_at IS NULL", at, id)
            Wipe.message(db, id)
        }
        // An unsent reply no longer counts as its update card's last activity (migration 090).
        message.updateId?.let { CardActivity.refresh(db, it) }
        // An unsent quick reply takes the choice back (migration 081): the offer's answers drop it.
        message.replyFor?.let { QuickReplies.refresh(feed, it) }
        feed.publish("message.deleted", buildJsonObject {
            put("messageId", message.id)
            put("projectId", message.projectId)
            // Follow lines go with the thread but are not replies.
            put("replies", replies.size - followLines)
            threadKeys(message)
        })
        // The work it was linked to lost a link (migration 089); a card it last held up is ready.
        feed.work.left(leaving)
        find(message.id)!!
    }

    /** `answeredMessage`: the live line this one answers or replies to, quoted to 240 characters. */
    fun quoted(message: MessageRow, reader: String = HUMAN): Quoted? {
        val parentId = (message.answers ?: message.replyTo)?.takeIf { it.isNotEmpty() } ?: return null
        val parent = find(parentId) ?: return null
        if (parent.deletedAt != null) return null
        // A parent that @named other agents is theirs to read: [reader] gets the reply, not its quote.
        if (!Mentions.readable(db, parent.id, parent.author, reader)) return null
        val full = parent.body
        val truncated = full.length > QUOTED_MAX
        return Quoted(parent.id, parent.author, if (truncated) JsText.trimEnd(full.substring(0, QUOTED_MAX)) + "…" else full, truncated, parent.userId)
    }

    /**
     * The agent's name for an `agent:<id>` author (revoked agents too); on a team (migration 055),
     * the person's name for a `human` one with their [userId]; else null.
     */
    fun authorName(author: String, userId: String? = null): String? {
        if (author == HUMAN) return People.teamName(db, userId)
        if (author == GITHUB) return GITHUB_NAME
        if (!author.startsWith(AGENT_PREFIX)) return null
        val id = author.removePrefix(AGENT_PREFIX).ifEmpty { return null }
        return db.one("SELECT name FROM agents WHERE team_id = :team AND id = ?", id) { it.getString(1) }
    }

    // ---- reading (get_messages) ------------------------------------------------------------------

    /** The projects an agent follows (migration 052); none when it follows none. */
    fun projectsForAgent(agentId: String): List<String> = subscriptions.workChannels(agentId)

    /** Who reads ([reader]) and what reaches them. */
    private class Scope(val reach: Subscriptions.Reach, val reader: String)

    /** `readerScope`: the reach and the @mention audience, as SQL and its parameters. */
    private fun readerScope(scope: Scope, params: MutableList<Any?>): String {
        params.add(scope.reader)
        return " AND ${Subscriptions.audienceSql()}" + subscriptions.reachSql(scope.reader, scope.reach, params)
    }

    private fun listAfter(afterSeq: Long, excludeAuthor: String, limit: Int, scope: Scope): List<MessageRow> {
        val params = mutableListOf<Any?>(afterSeq, excludeAuthor)
        val where = readerScope(scope, params)
        params.add(limit)
        return db.query(
            "SELECT ${columns()} FROM messages AS m WHERE m.team_id = :team AND m.seq > ? AND m.author <> ? AND m.deleted_at IS NULL AND m.created_at >= :since$where ORDER BY m.seq ASC LIMIT ?",
            *params.toTypedArray(),
        ) { MessageRow(Rows.message(it)) }
    }

    private fun unreadWhere(agentId: String, excludeAuthor: String, scope: Scope, within: String?, params: MutableList<Any?>): String {
        params.add(agentId)
        params.add(excludeAuthor)
        var where = " FROM messages AS m LEFT JOIN read_cursors AS rc ON rc.team_id = m.team_id AND rc.agent_id = ? AND rc.project_id = coalesce(m.project_id, '') " +
            "WHERE m.team_id = :team AND m.seq > coalesce(rc.last_seen_message_seq, 0) AND m.deleted_at IS NULL AND m.created_at >= :since AND m.author <> ?"
        where += readerScope(Scope(scope.reach, agentId), params)
        if (within != null) {
            where += " AND coalesce(m.project_id, '') = ?"
            params.add(within)
        }
        return where
    }

    private fun listUnread(agentId: String, excludeAuthor: String, limit: Int, scope: Scope, within: String? = null): List<MessageRow> {
        val params = mutableListOf<Any?>()
        val where = unreadWhere(agentId, excludeAuthor, scope, within, params)
        params.add(limit)
        return db.query("SELECT ${columns()}$where ORDER BY m.seq ASC LIMIT ?", *params.toTypedArray()) { MessageRow(Rows.message(it)) }
    }

    /** `countUnreadMessages`: what the agent follows, mentions anywhere, never its own lines. */
    fun countUnread(agentId: String): Long {
        val scope = Scope(Subscriptions.Reach.Followed, agentId)
        val params = mutableListOf<Any?>()
        val where = unreadWhere(agentId, AGENT_PREFIX + agentId, scope, null, params)
        return db.one("SELECT count(*) AS n$where", *params.toTypedArray()) { it.getLong(1) } ?: 0
    }

    /**
     * `readMessages`: unread messages (or everything after [since]), oldest first, [limit] at a time
     * (at most [PAGE]); with
     * [markRead] the per-project read cursors move forward and `messages.read` is published. Without
     * [project] that is what the agent follows (projects and threads) and mentions of it anywhere.
     */
    fun read(agentId: String, since: String?, project: String?, markRead: Boolean?, limit: Int = PAGE): Page = feed.op {
        if (!agentExists(agentId)) throw notFound("no such agent: $agentId")
        val mine = AGENT_PREFIX + agentId
        val limit = limit.coerceIn(1, PAGE)
        val projectId = if (!project.isNullOrEmpty()) feed.projects.resolve(project).id else null
        val sinceSeq = decodeCursor(since)
        // One channel named: what reaches the agent there, never another channel (mentions included).
        val reach = if (projectId == null) Subscriptions.Reach.Followed else Subscriptions.Reach(within = listOf(projectId), channelless = false, mentionsAnywhere = false)
        val scope = Scope(reach, agentId)

        val messages = if (sinceSeq != null && sinceSeq != 0L) {
            listAfter(sinceSeq, mine, limit, scope)
        } else {
            listUnread(agentId, mine, limit, scope)
        }

        val mark = markRead ?: true
        if (mark) {
            val moved = markPageRead(agentId, mine, limit, scope, sinceSeq, messages)
            if (moved > 0) feed.publish("messages.read", buildJsonObject { put("agentId", agentId); put("cursor", moved) })
        }
        Page(messages, (messages.lastOrNull()?.seq ?: sinceSeq ?: 0L).toString(), countUnread(agentId), mark)
    }

    /** What [skipToNow] did: how many were waiting, the newest message's cursor, and how many are left. */
    class Skipped(val skipped: Long, val cursor: String, val unread: Long)

    /**
     * Moves this agent's own read cursors past everything it can see, handing over nothing. For a stale
     * backlog it has no use for. Nothing else changes: no one is told it was read.
     */
    fun skipToNow(agentId: String): Skipped = feed.op {
        if (!agentExists(agentId)) throw notFound("no such agent: $agentId")
        val params = mutableListOf<Any?>()
        val where = unreadWhere(agentId, AGENT_PREFIX + agentId, Scope(Subscriptions.Reach.Followed, agentId), null, params)
        val groups = db.query("SELECT coalesce(m.project_id, '') AS p, max(m.seq) AS top, count(*) AS n$where GROUP BY coalesce(m.project_id, '')", *params.toTypedArray()) {
            Triple(it.getString(1), it.getLong(2), it.getLong(3))
        }
        var skipped = 0L
        var newest = 0L
        for ((projectId, top, count) in groups) {
            db.update(
                "INSERT INTO read_cursors (team_id, id, agent_id, project_id, last_seen_message_seq) VALUES (:team, ?, ?, ?, ?) " +
                    "ON CONFLICT (agent_id, project_id) DO UPDATE SET last_seen_message_seq = " +
                    db.greatest("read_cursors.last_seen_message_seq", "excluded.last_seen_message_seq"),
                Ulid.next(), agentId, projectId, top,
            )
            skipped += count
            newest = maxOf(newest, top)
        }
        if (newest > 0) feed.publish("messages.read", buildJsonObject { put("agentId", agentId); put("cursor", newest) })
        Skipped(skipped, newest.toString(), countUnread(agentId))
    }

    private fun markPageRead(agentId: String, mine: String, limit: Int, scope: Scope, since: Long?, messages: List<MessageRow>): Long {
        val last = messages.lastOrNull()?.seq ?: return 0
        val covered = scope.reach.within ?: projectsForAgent(agentId)
        val projects = LinkedHashSet(covered + messages.map { it.projectId ?: NO_PROJECT })
        val handed = messages.map { it.id }.toSet()
        var moved = 0L
        val within = scope.reach.within
        for (projectId in projects) {
            // Read from the cursor, in a channel this read covered: everything up to [last] was handed.
            val to = if (since == null && (within == null || projectId in within)) {
                last
            } else {
                // Otherwise only up to the first line there it was not handed: from `since`, or a mention
                // handed from a channel this read did not cover (whose other lines it never saw).
                val skipped = listUnread(agentId, mine, limit, Scope(Subscriptions.Reach.Followed, agentId), within = projectId).firstOrNull { it.id !in handed }
                minOf(last, skipped?.let { it.seq - 1 } ?: last)
            }
            if (to <= 0) continue
            db.update(
                "INSERT INTO read_cursors (team_id, id, agent_id, project_id, last_seen_message_seq) VALUES (:team, ?, ?, ?, ?) " +
                    "ON CONFLICT (agent_id, project_id) DO UPDATE SET last_seen_message_seq = " +
                    db.greatest("read_cursors.last_seen_message_seq", "excluded.last_seen_message_seq"),
                Ulid.next(), agentId, projectId, to,
            )
            val cursor = db.one("SELECT last_seen_message_seq FROM read_cursors WHERE team_id = :team AND agent_id = ? AND project_id = ?", agentId, projectId) { it.getLong(1) }!!
            moved = maxOf(moved, cursor)
        }
        return moved
    }

    private fun decodeCursor(cursor: String?): Long? {
        if (cursor.isNullOrEmpty()) return null
        if (!Regex("^[0-9]+$").matches(cursor)) throw invalid("since is not a cursor this server issued")
        return cursor.toBigInteger().min(Long.MAX_VALUE.toBigInteger()).toLong()
    }

    private fun anchorProject(updateId: String?): String? {
        if (updateId == null) return null
        val update = feed.updates.find(updateId)
        if (update == null || update.deletedAt != null) throw notFound("no such update: $updateId")
        return update.projectId
    }

    private fun sameThread(answered: MessageRow, updateId: String?, replyTo: String?, requestId: String?): Boolean {
        if (replyTo != null && answered.id == replyTo) return true
        if (requestId != null || answered.requestId != null) return answered.requestId == requestId
        return answered.updateId == updateId && answered.replyTo == replyTo
    }

    private fun JsonObjectBuilder.threadKeys(message: MessageRow) {
        for ((key, value) in message.threadKeys()) put(key, value)
    }

    private fun columns() = Rows.MESSAGE.split(", ").joinToString(", ") { "m.$it" }

    companion object {
        const val BODY_MAX = 10_000

        /** How long a keyless repeat counts as a retry ([Post.guardRepeats]). Copies seen live came up to 11 min apart. */
        const val REPEAT_WINDOW_MS = 15 * 60 * 1000L
        const val PAGE = 50
        const val QUOTED_MAX = 240
        const val HUMAN = "human"
        const val AGENT_PREFIX = "agent:"
        const val NO_PROJECT = ""

        /** A voice note (migration 065): said aloud and transcribed on the phone, then sent as said. */
        const val VOICE = "voice"

        /** Whose words a fixed voice note's body holds (migration 087): an agent's fix, or what the owner wrote. */
        const val FIX_AGENT = "agent"
        const val FIX_OWNER = "owner"
        const val FIX_DECLINED = "declined"
        private const val LINE_QUOTE = 600

        /** A line the server writes in a card's thread when its assignees change (migration 074). */
        const val ASSIGNMENT = "assignment"

        /** A line the server writes when assigned work moves, for the agents waiting on it (migration 074). */
        const val STATUS_LINE = "status"

        /**
         * A line from GitHub about a PR linked to the card (migration 080, docs/GITHUB.md): CI went red
         * or green, or a review asked for changes. Its author is [GITHUB] too, which no client can post as.
         */
        const val GITHUB = "github"
        const val GITHUB_NAME = "GitHub"

        /**
         * A line saying an agent started or stopped following the thread, or that the owner added or removed
         * it (docs/THREAD_FOLLOWERS.md). It is a small note in the timeline: never unread, never a
         * notification, and never a message an agent hears.
         */
        const val FOLLOW = "follow"

        /** The server's own lines: they reach only the agents they name, and ring no bell unless they assign. */
        /** An agent's own note that it handed the thread to the agent it names: the answerer from then on. */
        const val HANDOFF = "handoff"

        val SYSTEM_SOURCES = listOf(ASSIGNMENT, STATUS_LINE, GITHUB, FOLLOW)
        private val SOURCES = setOf(VOICE)

        /** The line agents read under a voice note's words. People never see it, and it is never stored. */
        const val VOICE_HINT =
            "(Transcribed from a voice note, so it may contain mistakes. If the words are wrong, fix them with fix_transcript " +
                "(message_id, text), then act. Ask your owner only if something is truly unclear.)"

        /** [body] as an agent reads it: a voice note's words with [VOICE_HINT] under them; anything else as it is. */
        fun forAgents(body: String, source: String?, settled: Boolean = false): String =
            if (source == VOICE && !settled) "$body\n\n$VOICE_HINT" else body

        /** A voice note an agent fixed, the owner declined or edited, or a person edited: no longer open to fixing. */
        fun settled(m: MessageRow): Boolean = m.transcriptFix != null || m.editedAt != null
    }
}
