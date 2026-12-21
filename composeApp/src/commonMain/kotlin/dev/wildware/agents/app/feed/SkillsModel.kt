package dev.wildware.agents.app.feed

import androidx.compose.runtime.Immutable
import dev.wildware.agents.SkillFile

/** One skill in the list. */
@Immutable
data class SkillRow(
    val name: String,
    val description: String,
    val enabled: Boolean,
    val changedBy: String,
    val changedByAgent: Boolean,
    val changedAgo: String,
)

/** The skill open. [canManage]: this person may switch it off, restore or delete it. */
@Immutable
data class OpenSkill(
    val name: String,
    val description: String,
    val instructions: String,
    val files: List<SkillFile>,
    val version: Long,
    val enabled: Boolean,
    val canManage: Boolean,
    val savedBy: String,
    val savedByAgent: Boolean,
    val savedAgo: String,
    /** Its kept versions while the history is up, newest first; empty while they are read. */
    val history: List<SkillVersionRow>? = null,
    val viewing: ViewedSkill? = null,
)

@Immutable
data class SkillVersionRow(
    val version: Long,
    val note: String,
    val savedBy: String,
    val savedByAgent: Boolean,
    val savedAgo: String,
    val restoredFrom: Long?,
)

/** An old version, as it read then. */
@Immutable
data class ViewedSkill(
    val version: Long,
    val description: String,
    val instructions: String,
    val files: List<SkillFile>,
    val savedBy: String,
    val savedAgo: String,
)

/** A save someone else beat: their words and this person's, to merge. */
@Immutable
data class SkillConflict(
    val theirsVersion: Long,
    val theirsBy: String,
    val theirsDescription: String,
    val theirsInstructions: String,
    val mineDescription: String,
    val mineInstructions: String,
    val mineNote: String,
)

@Immutable
data class SkillsState(
    /** The dashboard has skills; false hides every way in. */
    val available: Boolean = false,
    val loaded: Boolean = false,
    val query: String = "",
    val skills: List<SkillRow> = emptyList(),
    /** Why the open skill couldn't be read or changed. */
    val problem: String? = null,
    /** Why the list couldn't be read, until it is. */
    val listProblem: String? = null,
    /** A skill found to be deleted, so a form still open on it can say so. */
    val gone: String? = null,
    /** The name being opened. */
    val opening: String? = null,
    val open: OpenSkill? = null,
    /** A save or a restore is on its way. */
    val saving: Boolean = false,
    /** Why the last save was refused: the typed words stay. */
    val saveProblem: String? = null,
    val conflict: SkillConflict? = null,
)

/** Everything the Skills page asks for. */
sealed interface SkillsAction {
    /** The page is on screen, or (false) it has gone: the dashboard stops being read. */
    data class Show(val on: Boolean) : SkillsAction
    data class Search(val query: String) : SkillsAction
    data class Open(val name: String) : SkillsAction
    data object Close : SkillsAction
    class Create(val name: String, val description: String, val instructions: String, val note: String, val done: () -> Unit = {}) : SkillsAction
    /** Saves [name] over [baseVersion], the version the editing started from. */
    class Save(val name: String, val description: String, val instructions: String, val note: String, val baseVersion: Long, val done: () -> Unit = {}) : SkillsAction
    data class SetEnabled(val on: Boolean) : SkillsAction
    data object Delete : SkillsAction
    data class History(val open: Boolean) : SkillsAction
    data class ViewVersion(val version: Long?) : SkillsAction
    data class Restore(val version: Long) : SkillsAction
    /** The editor was opened or put away: whatever the last save said goes with it. */
    data object ClearProblem : SkillsAction
}
