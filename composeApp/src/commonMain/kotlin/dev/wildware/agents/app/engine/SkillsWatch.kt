package dev.wildware.agents.app.engine

import dev.wildware.agents.DashboardClient
import dev.wildware.agents.DashboardException
import dev.wildware.agents.DocAuthor
import dev.wildware.agents.Skill
import dev.wildware.agents.SkillChange
import dev.wildware.agents.SkillSave
import dev.wildware.agents.SkillSummary
import dev.wildware.agents.app.feed.OpenSkill
import dev.wildware.agents.app.feed.SkillConflict
import dev.wildware.agents.app.feed.SkillRow
import dev.wildware.agents.app.feed.SkillVersionRow
import dev.wildware.agents.app.feed.SkillsAction
import dev.wildware.agents.app.feed.SkillsState
import dev.wildware.agents.app.feed.ViewedSkill
import dev.wildware.agents.createSkill
import dev.wildware.agents.deleteSkill
import dev.wildware.agents.restoreSkill
import dev.wildware.agents.saveSkill
import dev.wildware.agents.setSkillEnabled
import dev.wildware.agents.skill
import dev.wildware.agents.skillVersion
import dev.wildware.agents.skillVersions
import dev.wildware.agents.skills
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The team's shared skills: read once as the app opens, to know whether this dashboard has them,
 * then kept current while the page is on screen ([changes] is the live stream's `skill.updated`).
 *
 * The words being typed are the editor's own, so a skill someone else changes is read again
 * without touching them; a save over an older version comes back as a [SkillConflict].
 */
class SkillsWatch(
    private val client: DashboardClient,
    private val scope: CoroutineScope,
    private val changes: Flow<SkillChange>,
    /** "5m ago", for a time in epoch milliseconds. */
    private val ago: (Long) -> String,
    /** Whether the live connection is up: a list never read is tried again when it is. */
    private val connected: Flow<Boolean> = emptyFlow(),
) {
    private val mutable = MutableStateFlow(SkillsState())
    val state: StateFlow<SkillsState> = mutable.asStateFlow()

    private var listing: Job? = null
    private var onScreen = false
    /** The dashboard has said whether it has skills. */
    private var answered = false
    /**
     * Counts the forms: it moves on when one is opened or put away, so a save's late answer never
     * lands on the next one.
     */
    private var form = 0
    /** The problem a failed re-read left, to take away once one works. */
    private var readProblem: String? = null

    init {
        launchList()
        scope.launch { changes.collect(::changed) }
        scope.launch { connected.collect { if (it && !answered) launchList() } }
    }

    fun handle(action: SkillsAction) {
        when (action) {
            is SkillsAction.Show -> {
                onScreen = action.on
                if (action.on) {
                    launchList()
                    mutable.value.open?.let { open -> scope.launch { reload(open.name) } }
                }
            }
            is SkillsAction.Search -> if (action.query != mutable.value.query) {
                mutable.update { it.copy(query = action.query) }
                launchList()
            }
            is SkillsAction.Open -> open(action.name)
            SkillsAction.Close -> mutable.update { it.copy(open = null, opening = null, problem = null) }
            is SkillsAction.Create -> create(action)
            is SkillsAction.Save -> save(action)
            is SkillsAction.SetEnabled -> change("switch it ${if (action.on) "on" else "off"}") { name ->
                val skill = client.setSkillEnabled(name, action.on)
                if (isOpen(name)) show(skill)
            }
            SkillsAction.Delete -> change("delete it") { name ->
                client.deleteSkill(name)
                mutable.update { if (it.open?.name == name) it.copy(open = null) else it }
            }
            is SkillsAction.History -> history(action.open)
            is SkillsAction.ViewVersion -> view(action.version)
            is SkillsAction.Restore -> restore(action.version)
            SkillsAction.ClearProblem -> {
                form++
                mutable.update { it.copy(saving = false, saveProblem = null, conflict = null, problem = null, gone = null) }
            }
        }
    }

    private fun changed(change: SkillChange) {
        val resync = change.change == "resync"
        // Off screen nothing is read, except to find out about skills after a connection that dropped.
        if (!onScreen) {
            if (resync && !mutable.value.available) launchList()
            return
        }
        launchList()
        val open = mutable.value.open ?: return
        if (!resync && change.name != open.name) return
        if (change.change == "deleted") {
            deleted(open.name)
            return
        }
        scope.launch { reload(open.name) }
    }

    private fun isOpen(name: String) = mutable.value.open?.name == name

    private fun deleted(name: String) =
        mutable.update { it.copy(open = null, gone = name, problem = "“$name” was deleted.") }

    private fun launchList() {
        listing?.cancel()
        listing = scope.launch { list() }
    }

    private suspend fun list() {
        val query = mutable.value.query
        try {
            val read = client.skills(query)
            answered = true
            mutable.update {
                if (read == null) it.copy(available = false, loaded = true, skills = emptyList(), listProblem = null)
                else it.copy(available = true, loaded = true, skills = read.map(::row), listProblem = null)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Throwable) {
            mutable.update { it.copy(loaded = true, listProblem = if (it.available) problemOf(failed, "read the skills") else null) }
        }
    }

    private fun open(name: String) {
        mutable.update { it.copy(opening = name, open = it.open?.takeIf { open -> open.name == name }, problem = null) }
        scope.launch {
            try {
                val skill = client.skill(name)
                if (mutable.value.opening != name) return@launch
                if (skill != null) show(skill)
                else {
                    mutable.update { it.copy(opening = null) }
                    deleted(name)
                    launchList()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                if (mutable.value.opening != name) return@launch
                mutable.update { it.copy(opening = null, problem = problemOf(failed, "open “$name”")) }
            }
        }
    }

    private suspend fun reload(name: String) {
        try {
            val skill = client.skill(name)
            if (!isOpen(name)) return
            if (skill == null) return deleted(name)
            mutable.update { if (it.problem == readProblem) it.copy(problem = null) else it }
            show(skill)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Throwable) {
            if (!isOpen(name)) return
            val said = problemOf(failed, "read “$name” again")
            readProblem = said
            mutable.update { it.copy(problem = said) }
        }
    }

    /** Puts [skill] on screen. A history that is up stays up, and is read again for a new version. */
    private fun show(skill: Skill) {
        val before = mutable.value.open?.takeIf { it.name == skill.name }
        mutable.update {
            it.copy(
                opening = null,
                gone = it.gone?.takeIf { gone -> gone != skill.name },
                open = OpenSkill(
                    name = skill.name, description = skill.description, instructions = skill.instructions, files = skill.files,
                    version = skill.version, enabled = skill.enabled, canManage = skill.canManage,
                    savedBy = nameOf(skill.updatedBy), savedByAgent = skill.updatedBy.kind == "agent", savedAgo = ago(skill.updatedAtMillis),
                    history = before?.history, viewing = before?.viewing,
                ),
            )
        }
        if (before?.history != null && before.version != skill.version) history(true)
    }

    private fun create(action: SkillsAction.Create) {
        if (mutable.value.saving) return
        mutable.update { it.copy(saving = true, saveProblem = null) }
        val from = form
        scope.launch {
            try {
                val made = client.createSkill(action.name, action.description, action.instructions, action.note.trim().ifEmpty { null })
                if (form == from) {
                    mutable.update { it.copy(saving = false, open = null) }
                    show(made)
                    action.done()
                }
                launchList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                if (form != from) return@launch
                mutable.update { it.copy(saving = false, saveProblem = problemOf(failed, "make “${action.name}”")) }
            }
        }
    }

    private fun save(action: SkillsAction.Save) {
        if (mutable.value.saving) return
        mutable.update { it.copy(saving = true, saveProblem = null) }
        val from = form
        scope.launch {
            try {
                val note = action.note.trim().ifEmpty { null }
                val result = client.saveSkill(action.name, action.baseVersion, action.description, action.instructions, note)
                // The form this was typed into has been put away: only its own skill takes the answer.
                if (form != from) {
                    if (result is SkillSave.Saved && isOpen(action.name)) show(result.skill)
                    launchList()
                    return@launch
                }
                when (result) {
                    is SkillSave.Saved -> {
                        mutable.update { it.copy(saving = false, conflict = null) }
                        if (isOpen(action.name)) show(result.skill)
                        action.done()
                        launchList()
                    }
                    is SkillSave.Conflict -> {
                        if (isOpen(action.name)) show(result.theirs)
                        mutable.update {
                            it.copy(
                                saving = false,
                                conflict = SkillConflict(
                                    theirsVersion = result.theirs.version, theirsBy = nameOf(result.theirs.updatedBy),
                                    theirsDescription = result.theirs.description, theirsInstructions = result.theirs.instructions,
                                    mineDescription = action.description, mineInstructions = action.instructions, mineNote = action.note,
                                ),
                            )
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                if (form != from) return@launch
                mutable.update { it.copy(saving = false) }
                if (failed is DashboardException && failed.status == 404) deleted(action.name)
                else mutable.update { it.copy(saveProblem = problemOf(failed, "save it")) }
            }
        }
    }

    /** A switch or a delete on the open skill. */
    private fun change(what: String, run: suspend (name: String) -> Unit) {
        val open = mutable.value.open ?: return
        mutable.update { it.copy(problem = null) }
        scope.launch {
            try {
                run(open.name)
                launchList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                if (isOpen(open.name)) mutable.update { it.copy(problem = problemOf(failed, what)) }
            }
        }
    }

    private fun history(on: Boolean) {
        val open = mutable.value.open ?: return
        if (!on) {
            openSkill { it.copy(history = null, viewing = null) }
            return
        }
        openSkill { it.copy(history = it.history ?: emptyList()) }
        scope.launch {
            try {
                val read = client.skillVersions(open.name)
                openSkill { skill ->
                    if (skill.name != open.name || skill.history == null) skill
                    else skill.copy(history = read.versions.map { v ->
                        SkillVersionRow(v.version, v.note.orEmpty(), nameOf(v.savedBy), v.savedBy.kind == "agent", ago(v.savedAtMillis), v.restoredFrom)
                    })
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                // Nothing to show means nothing to stay on: back to the skill, with the reason.
                openSkill { if (it.name == open.name && it.history.isNullOrEmpty()) it.copy(history = null) else it }
                if (isOpen(open.name)) mutable.update { it.copy(problem = problemOf(failed, "read its history")) }
            }
        }
    }

    private fun view(version: Long?) {
        val open = mutable.value.open ?: return
        if (version == null) {
            openSkill { it.copy(viewing = null) }
            return
        }
        scope.launch {
            try {
                val v = client.skillVersion(open.name, version)
                openSkill {
                    if (it.name != open.name) it
                    else it.copy(viewing = ViewedSkill(v.version, v.description, v.instructions, v.files, nameOf(v.savedBy), ago(v.savedAtMillis)))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                if (isOpen(open.name)) mutable.update { it.copy(problem = problemOf(failed, "read version $version")) }
            }
        }
    }

    private fun restore(version: Long) {
        val open = mutable.value.open ?: return
        if (mutable.value.saving) return
        mutable.update { it.copy(saving = true, problem = null) }
        val from = form
        scope.launch {
            try {
                val result = client.restoreSkill(open.name, version, open.version)
                if (form == from) mutable.update { it.copy(saving = false) }
                if (!isOpen(open.name)) {
                    launchList()
                    return@launch
                }
                when (result) {
                    is SkillSave.Saved -> {
                        openSkill { it.copy(history = null, viewing = null) }
                        show(result.skill)
                        launchList()
                    }
                    // Someone saved since this was read: show theirs, then the person can restore again.
                    is SkillSave.Conflict -> {
                        show(result.theirs)
                        mutable.update { it.copy(problem = "${nameOf(result.theirs.updatedBy)} saved a newer version first. Look again, then restore.") }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Throwable) {
                if (form == from) mutable.update { it.copy(saving = false) }
                if (isOpen(open.name)) mutable.update { it.copy(problem = problemOf(failed, "restore version $version")) }
            }
        }
    }

    private inline fun openSkill(change: (OpenSkill) -> OpenSkill) {
        mutable.update { state -> state.open?.let { state.copy(open = change(it)) } ?: state }
    }

    private fun row(s: SkillSummary) =
        SkillRow(s.name, s.description, s.enabled, nameOf(s.updatedBy), s.updatedBy.kind == "agent", ago(s.updatedAtMillis))

    private fun nameOf(who: DocAuthor) = who.name.ifBlank { "Someone" }

    private fun problemOf(failed: Throwable, what: String) =
        if (failed is DashboardException) "Couldn't $what. ${failed.message}" else "Couldn't $what. Check the connection and try again."
}
