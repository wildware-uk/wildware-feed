package dev.wildware.agents.app

import dev.wildware.agents.app.feed.PendingFile
import dev.wildware.agents.app.feed.toPending
import dev.wildware.agents.app.files.DiskFileSource
import dev.wildware.agents.app.session.FileOutboxStorage
import dev.wildware.agents.readAll
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Big files are copied into the outbox and read back a piece at a time, never whole. */
class DiskFilesTest {
    @Test
    fun `a big file is copied into the outbox in pieces and read back in ranges`() = runTest {
        val dir = Files.createTempDirectory("disk-files").toFile()
        try {
            // Over two copy chunks, so the copy goes in more than one piece.
            val bytes = ByteArray(2 * (1 shl 20) + 17) { (it % 251).toByte() }
            val picked = dir.resolve("film.mp4").apply { writeBytes(bytes) }
            val outbox = FileOutboxStorage(dir.resolve("outbox"))

            outbox.copyIn("f1", DiskFileSource(picked))
            val kept = assertNotNull(outbox.source("f1"))

            assertEquals(bytes.size.toLong(), kept.size)
            assertEquals(bytes.copyOfRange(1_048_570, 1_048_600).toList(), kept.read(1_048_570, 30).toList())
            assertEquals(17, kept.read(2L * (1 shl 20), 100).size, "fewer only where the file ends")
            assertEquals(bytes.toList(), kept.readAll().toList())
            assertTrue(dir.resolve("outbox/files").listFiles().orEmpty().none { it.name.endsWith(".part") }, "no half-written file is left")

            outbox.deleteFile("f1")
            assertNull(outbox.source("f1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a picked file is held in memory only when it is small`() {
        val dir = Files.createTempDirectory("disk-files").toFile()
        try {
            val small = dir.resolve("shot.png").apply { writeBytes(ByteArray(10)) }.toPending()
            val big = dir.resolve("film.mp4").apply { writeBytes(ByteArray((PendingFile.InMemoryBytes + 1).toInt())) }.toPending()
            assertNotNull(small?.bytes, "a picture shows its thumbnail")
            assertNull(big?.bytes)
            assertEquals(PendingFile.InMemoryBytes + 1, big?.size)
        } finally {
            dir.deleteRecursively()
        }
    }
}
