package dev.wildware.feed.server.db

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The Postgres reconnect path, with stand-in connections: a dropped connection is replaced on the next call. */
class ReconnectTest {
    private val closedMessage = "This connection has been closed."

    private fun real(): Connection = DriverManager.getConnection("jdbc:sqlite::memory:")

    /** A connection that behaves as [real] except for the calls [override] answers. */
    private fun wrapped(inner: Connection = real(), override: (String) -> Any? = { NONE }): Connection =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            val answer = override(method.name)
            if (answer !== NONE) answer else try {
                method.invoke(inner, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as Connection

    /** What Postgres does once its connection is closed: only `isClosed` and `close` still answer. */
    private fun dead(closed: Boolean, calls: MutableList<String> = mutableListOf()): Connection = wrapped { name ->
        calls += name
        when (name) {
            "isClosed" -> closed
            "close" -> Unit
            "getAutoCommit", "isValid" -> throw SQLException(closedMessage)
            else -> NONE
        }
    }

    private fun Database.one() = one("SELECT 1") { it.getInt(1) }

    @Test
    fun `a closed connection is replaced on the next statement`() {
        var opened = 0
        Database.forTest(dead(closed = true)) { opened++; real() }.use { db ->
            assertEquals(1, db.one())
            assertEquals(1, opened)
        }
    }

    @Test
    fun `a connection that cannot say its autoCommit is replaced though it says it is open`() {
        var opened = 0
        Database.forTest(dead(closed = false)) { opened++; real() }.use { db ->
            assertEquals(1, db.one())
            assertEquals(1, opened)
        }
    }

    @Test
    fun `a healthy connection is not checked before every statement`() {
        var validChecks = 0
        var opened = 0
        val healthy = wrapped { if (it == "isValid") { validChecks++; true } else NONE }
        Database.forTest(healthy) { opened++; real() }.use { db ->
            repeat(5) { assertEquals(1, db.one()) }
            assertEquals(0, validChecks)
            assertEquals(0, opened)
        }
    }

    @Test
    fun `a failed reconnect fails that call and the next call tries again`() {
        var attempts = 0
        Database.forTest(dead(closed = true)) {
            if (attempts++ == 0) throw SQLException("database unreachable") else real()
        }.use { db ->
            assertFailsWith<SQLException> { db.one() }
            assertEquals(1, db.one())
            assertEquals(2, attempts)
        }
    }

    @Test
    fun `a transaction on a dropped connection fails with its own error and the next call reconnects`() {
        var opened = 0
        var drop = false
        val first = wrapped { name ->
            when {
                !drop -> NONE
                name == "isClosed" -> true
                name == "commit" || name == "rollback" || name == "setAutoCommit" -> throw SQLException(closedMessage)
                name == "prepareStatement" -> throw SQLException("boom")
                else -> NONE
            }
        }
        Database.forTest(first) { opened++; real() }.use { db ->
            val e = assertFailsWith<SQLException> { db.transaction { drop = true; db.one() } }
            assertEquals("boom", e.message)
            assertEquals(1, db.one())
            assertEquals(1, opened)
        }
    }

    @Test
    fun `a database closed on purpose does not reconnect`() {
        var opened = 0
        val db = Database.forTest(real()) { opened++; real() }
        db.close()
        assertFailsWith<SQLException> { db.one() }
        assertEquals(0, opened)
    }

    private companion object {
        val NONE = Any()
    }
}
