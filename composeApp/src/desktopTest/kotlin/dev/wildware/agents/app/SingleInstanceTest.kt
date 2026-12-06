package dev.wildware.agents.app

import dev.wildware.agents.app.desktop.SingleInstance
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingleInstanceTest {
    private val dir: File = Files.createTempDirectory("single").toFile()
    private val made = mutableListOf<SingleInstance>()
    private fun instance() = SingleInstance(dir).also { made += it }

    @AfterTest fun cleanUp() { made.forEach { it.close() }; dir.deleteRecursively() }

    private fun first(): Pair<SingleInstance, LinkedBlockingQueue<String>> {
        val one = instance()
        assertTrue(one.acquire())
        val shown = LinkedBlockingQueue<String>()
        one.listen { shown.put(it ?: "none") }
        return one to shown
    }

    private fun send(line: ByteArray) {
        val (port) = File(dir, SingleInstance.PORT_FILE).readLines().map { it.trim() }
        Socket(InetAddress.getLoopbackAddress(), port.toInt()).use { it.getOutputStream().apply { write(line); flush() } }
    }

    @Test fun `the second copy does not get the lock`() {
        first()
        assertFalse(instance().acquire())
    }

    @Test fun `the second copy hands over and the first shows with the link`() {
        val (_, shown) = first()
        assertTrue(instance().handOver("agents://invite?x=1"))
        assertEquals("agents://invite?x=1", shown.poll(3, TimeUnit.SECONDS))
        assertTrue(instance().handOver(null))
        assertEquals("none", shown.poll(3, TimeUnit.SECONDS))
    }

    @Test fun `a wrong token is ignored`() {
        val (_, shown) = first()
        send("""{"token":"nope","open":"agents://invite?x=1"}""".plus("\n").toByteArray())
        assertNull(shown.poll(500, TimeUnit.MILLISECONDS))
    }

    @Test fun `an over-long line is dropped`() {
        val (_, shown) = first()
        val token = File(dir, SingleInstance.PORT_FILE).readLines()[1].trim()
        val long = """{"token":"$token","open":"${"a".repeat(5000)}"}""" + "\n"
        send(long.toByteArray())
        assertNull(shown.poll(500, TimeUnit.MILLISECONDS))
    }

    @Test fun `releasing the lock lets a new copy take it`() {
        val (one, _) = first()
        one.close()
        assertTrue(instance().acquire())
    }

    @Test fun `a stale port file leads to already running, not a second app`() {
        val one = instance()
        assertTrue(one.acquire()) // lock held, nothing listening
        File(dir, SingleInstance.PORT_FILE).writeText("1\nstale\n")
        val two = instance()
        assertFalse(two.acquire())
        assertFalse(two.handOver(null, attempts = 2, pauseMs = 50))
    }
}
