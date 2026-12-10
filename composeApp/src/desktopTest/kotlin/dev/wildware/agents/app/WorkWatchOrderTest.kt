package dev.wildware.agents.app

import dev.wildware.agents.CardRef
import dev.wildware.agents.DashboardClient
import dev.wildware.agents.WorkChange
import dev.wildware.agents.app.engine.WorkWatch
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Work details answers can come back out of order (docs/WORK_DETAILS.md): an older, slower answer
 * never draws over a newer one, whether it is a card's read, a change, or the full reload.
 */
class WorkWatchOrderTest {
    private val card = CardRef("message", "m1")

    private fun details(size: Int) = """{"card":{"kind":"message","id":"m1"},"size":$size,"ready":true}"""

    /** A server whose answers wait on gates the test opens, one queue per kind of request. */
    private class Gated {
        val reads = ArrayDeque<Pair<CompletableDeferred<Unit>, String>>()
        val alls = ArrayDeque<Pair<CompletableDeferred<Unit>, String>>()
        val changes = ArrayDeque<Pair<CompletableDeferred<Unit>, String>>()
        var started = 0

        fun queue(list: ArrayDeque<Pair<CompletableDeferred<Unit>, String>>, body: String, open: Boolean = false) =
            CompletableDeferred<Unit>().also { if (open) it.complete(Unit); list.addLast(it to body) }
    }

    private fun run(block: suspend CoroutineScope.(WorkWatch, Gated) -> Unit) = runBlocking {
        val gated = Gated()
        val client = DashboardClient("https://dash.test/", "device-key", MockEngine { request ->
            val list = when {
                request.method == HttpMethod.Post -> gated.changes
                request.url.encodedPath == "/api/work" -> gated.alls
                else -> gated.reads
            }
            val (gate, body) = list.removeFirst()
            gated.started++
            gate.await()
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val scope = CoroutineScope(coroutineContext + kotlinx.coroutines.SupervisorJob())
        try {
            block(scope, WorkWatch(client, scope), gated)
        } finally {
            scope.cancel()
            client.close()
        }
    }

    private suspend fun until(what: () -> Boolean) = withTimeout(5_000) { while (!what()) delay(5) }

    @Test
    fun aSlowOlderReadNeverDrawsOverANewerOne() = run { watch, gated ->
        val old = gated.queue(gated.reads, details(3))
        gated.queue(gated.reads, details(5), open = true)
        watch.changed(card)
        until { gated.started == 1 }
        watch.changed(card)
        until { watch.details.value[card]?.size == 5 }
        old.complete(Unit)
        delay(100)
        assertEquals(5, watch.details.value[card]?.size)
    }

    @Test
    fun aSlowReloadKeepsACardReadAfterItBegan() = run { watch, gated ->
        val all = gated.queue(gated.alls, """{"details":[${details(3)}],"sizes":[1,2,3,5,8,13]}""")
        gated.queue(gated.reads, details(8), open = true)
        watch.reload()
        until { gated.started == 1 }
        watch.changed(card)
        until { watch.details.value[card]?.size == 8 }
        all.complete(Unit)
        delay(100)
        assertEquals(8, watch.details.value[card]?.size)
    }

    @Test
    fun aReadStartedBeforeAChangeNeverDrawsOverItsAnswer() = run { watch, gated ->
        val read = gated.queue(gated.reads, details(3))
        gated.queue(gated.changes, details(13), open = true)
        watch.changed(card)
        until { gated.started == 1 }
        watch.change(card, WorkChange.size(13))
        until { watch.details.value[card]?.size == 13 }
        read.complete(Unit)
        delay(100)
        assertEquals(13, watch.details.value[card]?.size)
    }

    @Test
    fun aReadBeforeAReloadIsStaleOnceTheReloadLands() = run { watch, gated ->
        val read = gated.queue(gated.reads, details(3))
        gated.queue(gated.alls, """{"details":[${details(5)}],"sizes":[1,2,3,5,8,13]}""", open = true)
        watch.changed(card)
        until { gated.started == 1 }
        watch.reload()
        until { watch.details.value[card]?.size == 5 }
        read.complete(Unit)
        delay(100)
        assertEquals(5, watch.details.value[card]?.size)
    }
}
