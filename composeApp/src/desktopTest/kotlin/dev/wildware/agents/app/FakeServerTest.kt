package dev.wildware.agents.app

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test

class FakeServerTest {
    /** A test can end while the app is still opening its live stream. */
    @Test
    fun closingWhileStreamsAreStillBeingOpenedIsSafe() = runBlocking {
        withTimeout(60_000) {
            repeat(500) {
                val server = FakeServer()
                val client = HttpClient(server.engine())
                val opening = List(20) {
                    launch(Dispatchers.Default) { client.prepareGet("https://a.test/api/stream").execute { } }
                }
                repeat(20) {
                    server.close()
                    yield()
                }
                opening.joinAll()
                client.close()
            }
        }
    }
}
