package dev.wildware.agents

import kotlin.test.Test
import kotlin.test.assertEquals

/** The level audio clips play at: full at first, remembered, and unmute goes back to where it was. */
class ClipVolumeTest {
    @Test
    fun startsFullAndRemembersWhatWasSaved() {
        val store = MemoryTextStore()
        val setting = ClipVolumeSetting(store)
        assertEquals(1f, setting.volume.value)
        setting.set(0.4f)
        setting.save()
        assertEquals(0.4f, ClipVolumeSetting(store).volume.value)
    }

    @Test
    fun nothingIsWrittenUntilSaved() {
        val store = MemoryTextStore()
        val setting = ClipVolumeSetting(store)
        setting.set(0.7f)
        setting.set(0.3f)
        assertEquals(0.3f, setting.volume.value)
        assertEquals(null, store.read())
    }

    @Test
    fun muteAndUnmuteGoBackToTheLastLevelEvenAfterARestart() {
        val store = MemoryTextStore()
        val setting = ClipVolumeSetting(store)
        setting.set(0.6f)
        setting.save()
        setting.toggleMute()
        assertEquals(0f, setting.volume.value)
        val again = ClipVolumeSetting(store)
        assertEquals(0f, again.volume.value)
        again.toggleMute()
        assertEquals(0.6f, again.volume.value)
    }

    @Test
    fun draggingDownToNothingKeepsTheLevelFromBeforeTheDrag() {
        val setting = ClipVolumeSetting(MemoryTextStore("0.5 0.5"))
        setting.set(0.01f)
        setting.set(0f)
        setting.save()
        setting.toggleMute()
        assertEquals(0.5f, setting.volume.value)
    }

    @Test
    fun unmuteGoesBackToALevelThatWasHeardButNotYetSaved() {
        val setting = ClipVolumeSetting(MemoryTextStore("0.8 0.8"))
        setting.set(0.3f)
        setting.toggleMute()
        setting.toggleMute()
        assertEquals(0.3f, setting.volume.value)
    }

    @Test
    fun badStoredTextGivesASaneLevel() {
        for (text in listOf("", "loud", "NaN", "Infinity")) {
            assertEquals(1f, ClipVolumeSetting(MemoryTextStore(text)).volume.value, "stored '$text'")
        }
        assertEquals(1f, ClipVolumeSetting(MemoryTextStore("7")).volume.value)
        assertEquals(0f, ClipVolumeSetting(MemoryTextStore("-3")).volume.value)
        val muted = ClipVolumeSetting(MemoryTextStore("0 junk"))
        muted.toggleMute()
        assertEquals(1f, muted.volume.value)
    }

    @Test
    fun levelsOutOfRangeAreHeldInside() {
        val setting = ClipVolumeSetting(MemoryTextStore())
        setting.set(2f)
        assertEquals(1f, setting.volume.value)
        setting.set(-1f)
        assertEquals(0f, setting.volume.value)
        setting.set(Float.NaN)
        assertEquals(0f, setting.volume.value)
    }
}
