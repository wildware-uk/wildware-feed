package dev.wildware.agents.app.sound

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The app's sound follows the silent switch except while something holds it loud. */
class LoudClaimsTest {
    private val applied = mutableListOf<AudioMode>()
    private val claims = LoudClaims { applied += it }

    @Test
    fun `nothing playing is quiet and ordinary sounds play`() {
        assertEquals(AudioMode.Quiet, claims.mode)
        assertTrue(claims.ordinarySoundsPlay)
        assertEquals(emptyList(), applied)
    }

    @Test
    fun `a video is loud while it plays and quiet again once it stops`() {
        val video = claims.claim(AudioMode.Loud)
        assertEquals(AudioMode.Loud, claims.mode)
        assertFalse(claims.ordinarySoundsPlay)
        video.release()
        assertEquals(AudioMode.Quiet, claims.mode)
        assertTrue(claims.ordinarySoundsPlay)
        assertEquals(listOf(AudioMode.Loud, AudioMode.Quiet), applied)
    }

    @Test
    fun `giving a claim back twice changes nothing`() {
        val video = claims.claim(AudioMode.Loud)
        val voice = claims.claim(AudioMode.Loud)
        video.release()
        video.release()
        assertEquals(AudioMode.Loud, claims.mode)
        voice.release()
        assertEquals(AudioMode.Quiet, claims.mode)
        assertEquals(listOf(AudioMode.Loud, AudioMode.Quiet), applied)
    }

    @Test
    fun `the loudest claim wins and the quieter one comes back after it`() {
        val critical = claims.claim(AudioMode.LoudMixed)
        val video = claims.claim(AudioMode.Loud)
        video.release()
        assertEquals(AudioMode.LoudMixed, claims.mode)
        critical.release()
        assertEquals(listOf(AudioMode.LoudMixed, AudioMode.Loud, AudioMode.LoudMixed, AudioMode.Quiet), applied)
    }

    @Test
    fun `ordinary moments are never critical`() {
        val critical = Sound.entries.filter { it.critical }.toSet()
        assertEquals(
            setOf(Sound.Critical, Sound.CriticalInfo, Sound.CriticalSuccess, Sound.CriticalWarning, Sound.CriticalError),
            critical,
        )
    }

    @Test
    fun `nothing changes the audio while a voice note records`() {
        for (mode in AudioMode.entries) {
            assertFalse(shouldSetAudio(mode, AudioCategory.Recording, changed = true))
            assertFalse(shouldSetAudio(mode, AudioCategory.Recording, changed = false))
        }
    }

    @Test
    fun `a changed claim always sets the audio`() {
        for (mode in AudioMode.entries) {
            for (current in AudioCategory.entries - AudioCategory.Recording) {
                assertTrue(shouldSetAudio(mode, current, changed = true))
            }
        }
    }

    @Test
    fun `a check sets the audio only when it is wrong`() {
        assertFalse(shouldSetAudio(AudioMode.Quiet, AudioCategory.Ambient, changed = false))
        assertTrue(shouldSetAudio(AudioMode.Quiet, AudioCategory.Playback, changed = false))
        assertTrue(shouldSetAudio(AudioMode.Quiet, AudioCategory.Other, changed = false))
        assertFalse(shouldSetAudio(AudioMode.Loud, AudioCategory.Playback, changed = false))
        assertTrue(shouldSetAudio(AudioMode.Loud, AudioCategory.Ambient, changed = false))
        assertFalse(shouldSetAudio(AudioMode.LoudMixed, AudioCategory.Playback, changed = false))
    }
}
