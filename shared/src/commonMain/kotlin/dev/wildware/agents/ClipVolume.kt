package dev.wildware.agents

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * How loud audio clips play on this device, from 0 to 1: one level for every clip, full until
 * changed. Also remembers the last level that could be heard, for unmute to go back to.
 */
class ClipVolumeSetting(private val store: TextStore) {
    private val state: MutableStateFlow<Float>
    private var audible: Float
    private var unsaved = false

    init {
        val saved = runCatching { store.read() }.getOrNull()?.trim()?.split(' ').orEmpty()
        val level = level(saved.getOrNull(0)) ?: Full
        state = MutableStateFlow(level)
        audible = level.takeIf { it > 0f } ?: level(saved.getOrNull(1))?.takeIf { it > 0f } ?: Full
    }

    val volume: StateFlow<Float> = state.asStateFlow()

    /** Changes the level now without writing it down: call [save] when the drag ends. */
    fun set(volume: Float) {
        if (volume.isNaN()) return
        state.value = volume.coerceIn(0f, Full)
        unsaved = true
    }

    /** Writes a changed level down, so it is still there next time. */
    fun save() {
        if (!unsaved) return
        unsaved = false
        val level = state.value
        if (level > 0f) audible = level
        runCatching { store.write("$level $audible") }
    }

    /** Silences the clips, or brings back the last level that could be heard. */
    fun toggleMute() {
        val level = state.value
        if (level > 0f) audible = level
        set(if (level > 0f) 0f else audible)
        save()
    }

    private fun level(text: String?): Float? = text?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, Full)

    private companion object {
        const val Full = 1f
    }
}
