package dev.wildware.agents.app

import dev.wildware.agents.MemoryOutboxStorage
import dev.wildware.agents.MemoryTextStore
import dev.wildware.agents.app.engine.AppModel
import dev.wildware.agents.app.engine.AppScreen
import dev.wildware.agents.app.session.AppPlatform
import dev.wildware.agents.app.session.MemorySessionStore
import dev.wildware.agents.app.session.SavedSession
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The iPhone throws its screen away and builds a new one (RenderRefreshPolicy): the old screen's
 * model closes once, and the new one opens the team only after the old one has settled.
 */
class ModelCloseTest {
    private val server = FakeServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** One phone: both models read the same saved teams and outbox. */
    private val platform = AppPlatform(
        MemorySessionStore(SavedSession("https://feed.test", "key-1", "Test device")),
        MemoryTextStore(),
        MemoryOutboxStorage(),
        { server.engine() },
        "Test device",
        imageCacheDir = null,
        teamList = MemoryTextStore(),
    )

    @AfterTest
    fun tidy() {
        server.close()
        scope.cancel()
    }

    private fun model() = AppModel(platform, scope, accountService = "")

    private suspend fun AppModel.signedIn() = withTimeout(10_000) { screen.first { it is AppScreen.Signed } }

    @Test
    fun closingTwiceClosesOnce() = runBlocking {
        val model = model()
        model.signedIn()
        val closes = AtomicInteger()

        model.close { closes.incrementAndGet() }
        model.close { closes.incrementAndGet() }

        withTimeout(10_000) { while (closes.get() == 0) delay(20) }
        delay(200)
        assertEquals(1, closes.get())
    }

    @Test
    fun startupReadsTheSavedTeamsOnlyOnceItHasTheLock() = runBlocking {
        // Nothing saved when the model is made: it starts on sign-in.
        val emptyPlatform = AppPlatform(MemorySessionStore(), MemoryTextStore(), MemoryOutboxStorage(), { server.engine() }, "Test device", imageCacheDir = null, teamList = MemoryTextStore())
        AppModel.teamChanges.lock()
        val fresh = try {
            val fresh = AppModel(emptyPlatform, scope, accountService = "")
            assertIs<AppScreen.SigningIn>(fresh.screen.value)
            // Another model finishes the first sign-in's save while this one waits for the lock.
            val saved = dev.wildware.agents.app.session.TeamList(emptyPlatform.sessions, emptyPlatform.teamList, { 0L })
            saved.activate(saved.add(SavedSession("https://feed.test", "key-1", "Test device")).first.key)
            delay(200)
            fresh
        } finally {
            AppModel.teamChanges.unlock()
        }
        fresh.signedIn()
        Unit
    }

    @Test
    fun aNewModelOpensItsTeamOnlyOnceTheOldOneHasSettled() = runBlocking {
        val old = model()
        old.signedIn()
        val closed = AtomicInteger()

        // A change of team is under way somewhere: the old model's close waits its turn.
        AppModel.teamChanges.lock()
        val fresh = try {
            old.close { closed.incrementAndGet() }
            val fresh = model()
            delay(300)
            assertEquals(0, closed.get(), "the old model settles only after the change under way")
            assertIs<AppScreen.Opening>(fresh.screen.value, "the new model waits for the old one to settle, showing no sign-in form")
            fresh
        } finally {
            AppModel.teamChanges.unlock()
        }
        fresh.signedIn()
        assertEquals(1, closed.get(), "the old model had settled before the new one opened its team")
    }
}
