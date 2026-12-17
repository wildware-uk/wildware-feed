package dev.wildware.feed.server.media

import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.domain.Reads
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Videos Windows and iPhones can't decode are flagged with the fix (migration 092); the rest are left alone. */
class PlaybackCheckTest {
    @TempDir
    lateinit var dir: Path

    private val db = Database.memory()

    @AfterTest
    fun close() = db.close()

    @Test
    fun `plain 8-bit 4-2-0 h264 is not flagged`() {
        assertNull(PlaybackCheck.warning("h264", "yuv420p", "High"))
        assertNull(PlaybackCheck.warning("h264", "yuvj420p", "High"))
    }

    @Test
    fun `h264 in 4-4-4, 4-2-2 or 10-bit is flagged with the fix`() {
        val w = assertNotNull(PlaybackCheck.warning("h264", "yuv444p", "High 4:4:4 Predictive"))
        assertContains(w, "H.264 4:4:4, High 4:4:4 Predictive (yuv444p)")
        assertContains(w, "won't play in the Windows app or on iPhone")
        assertContains(w, "-pix_fmt yuv420p")
        assertContains(w, "-vf \"scale=trunc(iw/2)*2:trunc(ih/2)*2\"")
        assertContains(w, "-movflags +faststart")
        assertContains(assertNotNull(PlaybackCheck.warning("h264", "yuv422p")), "4:2:2")
        assertContains(assertNotNull(PlaybackCheck.warning("h264", "yuv420p10le")), "10-bit")
    }

    @Test
    fun `hevc av1 and vp9 are flagged only when the chroma is not 4-2-0`() {
        // iPhones play 10-bit 4:2:0 HEVC (Main10), so it is left alone.
        assertNull(PlaybackCheck.warning("hevc", "yuv420p10le"))
        assertNull(PlaybackCheck.warning("av1", "yuv420p10le"))
        assertNull(PlaybackCheck.warning("vp9", "yuv420p10le"))
        assertNull(PlaybackCheck.warning("hevc", "yuv420p"))
        assertNull(PlaybackCheck.warning("vp9", "yuv420p"))
        assertContains(assertNotNull(PlaybackCheck.warning("hevc", "yuv444p")), "HEVC 4:4:4")
        assertNotNull(PlaybackCheck.warning("av1", "yuv444p"))
        assertNotNull(PlaybackCheck.warning("vp9", "yuv422p10le"))
    }

    @Test
    fun `audio-only and unknown formats are not flagged`() {
        assertNull(PlaybackCheck.warning(null, null))
        assertNull(PlaybackCheck.warning(null, "yuv444p"))
        assertNull(PlaybackCheck.warning("h264", null))
        assertNull(PlaybackCheck.warning("mpeg4", "yuv444p"))
    }

    @Test
    fun `the probe reads pix_fmt and profile from ffprobe's json`() {
        val script = dir.resolve("ffprobe")
        Files.writeString(
            script,
            "#!/bin/sh\ncat <<'EOF'\n" +
                """{"streams":[{"codec_type":"audio","codec_name":"aac"},{"codec_type":"video","codec_name":"h264","profile":"High 4:4:4 Predictive","pix_fmt":"yuv444p","width":640,"height":360}],"format":{"duration":"1.5"}}""" +
                "\nEOF\n",
        )
        script.toFile().setExecutable(true)
        val probe = FfmpegTools(ffprobe = script.toString()).probe("ignored.mp4")
        assertEquals("yuv444p", probe.pixFmt)
        assertEquals("High 4:4:4 Predictive", probe.profile)
        assertEquals("h264", probe.videoCodec)
        assertNotNull(PlaybackCheck.warning(probe.videoCodec, probe.pixFmt, probe.profile))
    }

    private fun media(id: String, warning: String?): Map<String, Any?> {
        db.update("INSERT INTO projects (id, slug, name, status, created_at, updated_at) VALUES ('P$id', 'p$id', 'P', 'active', 1, 1) ON CONFLICT DO NOTHING")
        db.update("INSERT INTO agents (id, name, token_hash, created_at) VALUES ('A$id', 'r$id', 'h$id', 1)")
        db.update("INSERT INTO updates (id, project_id, agent_id, body, created_at) VALUES (?, ?, ?, 'b', 1)", "U$id", "P$id", "A$id")
        db.update(
            "INSERT INTO media (id, author, update_id, kind, mime, bytes, sha256, status, created_at, playback_warning) VALUES (?, 'agent:A', ?, 'video', 'video/mp4', 3, 'abc', 'ready', 1, ?)",
            "M$id", "U$id", warning,
        )
        return Reads(db) { 1L }.mediaFor("update_id", "U$id").single()
    }

    @Test
    fun `the media json carries playbackWarning when set and leaves it out when not`() {
        assertEquals("fix me", media("1", "fix me")["playbackWarning"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        assertFalse(media("2", null).containsKey("playbackWarning"))
    }

    @Test
    fun `the upload answer carries it too`() {
        media("3", "fix me")
        val uploads = Uploads(db, MediaPaths(dir.toString()), "secret", { "http://x" }, 1, 1, 1)
        assertEquals("fix me", (uploads.mediaView("M3")!!["playbackWarning"] as kotlinx.serialization.json.JsonPrimitive).content)
        media("4", null)
        assertFalse(uploads.mediaView("M4")!!.containsKey("playbackWarning"))
    }
}
