package dev.wildware.agents.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.wildware.agents.app.design.AccessibilityPrefs
import dev.wildware.agents.app.session.AppPlatform
import dev.wildware.agents.app.session.MemorySessionStore
import dev.wildware.agents.app.session.SavedSession
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.assertContains
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.io.IOException
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.input.key.Key
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** The Skills page in the running app: the way in, the list, one skill, writing one, and a change arriving live. */
@OptIn(ExperimentalTestApi::class)
class SkillsTest {
    private val server = FakeServer()

    @AfterTest
    fun closeStreams() = server.close()

    private val sam = """{"kind":"person","name":"Sam"}"""

    private fun summary(name: String, version: Int, enabled: Boolean = true) =
        """"id":"$name","name":"$name","description":"How to do the $name job, and when to.","version":$version,""" +
            """"enabled":$enabled,"fileCount":2,"createdBy":$sam,"updatedBy":$sam,"createdAt":"2026-12-01T10:00:00Z",""" +
            """"updatedAt":"2026-12-01T10:00:00Z","canManage":true"""

    private fun detail(version: Int, words: String) =
        """{"skill":{${summary("release-notes", version)},"instructions":"$words",""" +
            """"files":[{"path":"SKILL.md","content":"x","executable":false},{"path":"scripts/list.sh","content":"echo hello","executable":true}]}}"""

    private fun answers() {
        server.docAnswers["GET /api/skills"] = 200 to
            """{"skills":[{${summary("deploy-check", 1, enabled = false)}},{${summary("release-notes", 2)}}]}"""
        server.docAnswers["GET /api/skills/release-notes"] = 200 to
            detail(2, "## Steps\\n\\n1. Read what changed.\\n2. Write **plain** words.\\n3. Keep it short.")
    }

    private fun ComposeUiTest.app(width: Int, height: Int) {
        val platform = AppPlatform.inMemory(engine = { server.engine() }, sessions = MemorySessionStore(SavedSession("https://dash.test", "key-1", "Test device")))
        setContent { Box(Modifier.size(width.dp, height.dp)) { AgentsApp(platform, dark = true, accessibility = AccessibilityPrefs()) } }
        waitForNode(hasText("Fixed the unread counts"))
    }

    private fun ComposeUiTest.waitForNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        try {
            waitUntil(timeoutMillis = 10_000) { onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        } catch (timeout: Throwable) {
            throw AssertionError("never saw ${matcher.description}; the screen had:\n" + onRoot().printToString(), timeout)
        }
        return onAllNodes(matcher).onFirst()
    }

    private fun ComposeUiTest.click(matcher: SemanticsMatcher) = waitForNode(matcher and hasClickAction()).performClick()

    private fun ComposeUiTest.type(field: String, text: String) =
        waitForNode(hasContentDescription(field) and hasSetTextAction()).performTextInput(text)

    private fun ComposeUiTest.picture(name: String) {
        waitForIdle()
        val dir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
        ImageIO.write(onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", File(dir, "$name.png"))
    }

    @Test
    fun theSidebarOpensTheTeamsSkillsAndOneReadsWithItsFiles() = runDesktopComposeUiTest(width = 1440, height = 900) {
        answers()
        app(1440, 900)
        click(hasText("Skills"))
        waitForNode(hasText("deploy-check"))
        waitForNode(hasText("Off"))
        click(hasText("release-notes"))
        waitForNode(hasText("Read what changed.", substring = true))
        picture("skills-wide")
        click(hasText("scripts/list.sh"))
        waitForNode(hasText("echo hello"))
        picture("skills-wide-file")
    }

    @Test
    fun aDashboardWithoutSkillsShowsNoWayIn() = runDesktopComposeUiTest(width = 1440, height = 900) {
        app(1440, 900)
        waitUntil(timeoutMillis = 10_000) { server.calls.any { it == "/api/skills" } }
        waitForIdle()
        assertTrue(onAllNodes(hasText("Skills")).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun aChangeSomeoneElseMadeNeverTouchesWhatIsBeingTyped() = runDesktopComposeUiTest(width = 1440, height = 900) {
        answers()
        app(1440, 900)
        click(hasText("Skills"))
        click(hasText("release-notes"))
        click(hasText("Edit"))
        type("What changed", "my note")
        picture("skills-wide-edit")
        server.docAnswers["GET /api/skills/release-notes"] = 200 to detail(3, "Theirs now.")
        server.push("skill.updated", """{"name":"release-notes","version":3,"change":"edited"}""")
        waitForNode(hasText("Someone saved version 3", substring = true))
        waitForNode(hasText("my note"))
        waitForNode(hasText("Read what changed.", substring = true))
        click(hasText("Cancel"))
        waitForNode(hasText("Discard changes?"))
        picture("skills-wide-discard")
        click(hasText("Discard"))
        waitForNode(hasText("Theirs now.", substring = true))
    }

    @Test
    fun aPhoneReachesSkillsFromTheDrawerAndWritesOne() = runDesktopComposeUiTest(width = 390, height = 844) {
        answers()
        app(390, 844)
        click(hasText("Projects"))
        click(hasText("Skills"))
        waitForNode(hasText("release-notes"))
        picture("skills-phone-list")
        click(hasContentDescription("New skill"))
        type("Name of the skill", "Bad Name")
        waitForNode(hasText("Use small letters", substring = true))
        picture("skills-phone-new")
        click(hasText("Cancel"))
        click(hasText("Discard"))
        click(hasText("release-notes"))
        waitForNode(hasText("Read what changed.", substring = true))
        picture("skills-phone-one")
        server.docAnswers["GET /api/skills/release-notes/versions"] = 200 to
            """{"versions":[{"version":2,"note":"Shorter steps","savedBy":$sam,"savedAt":"2026-12-01T10:00:00Z","fileCount":2}],"kept":50}"""
        click(hasContentDescription("History"))
        waitForNode(hasText("Shorter steps"))
        picture("skills-phone-history")
    }

    @Test
    fun anOldVersionIsReadAndASaveSomeoneBeatIsMerged() = runDesktopComposeUiTest(width = 390, height = 844) {
        answers()
        val old = """"version":1,"description":"The first words.","note":"Made it","savedBy":$sam,"savedAt":"2026-12-01T10:00:00Z","fileCount":1"""
        server.docAnswers["GET /api/skills/release-notes/versions"] = 200 to """{"versions":[{$old}],"kept":50}"""
        server.docAnswers["GET /api/skills/release-notes/versions/1"] = 200 to """{"version":{$old,"instructions":"Just write it.","files":[]}}"""
        server.docAnswers["PUT /api/skills/release-notes"] = 409 to
            """{"error":"conflict","message":"Someone saved first.","baseVersion":2,${detail(3, "Theirs now.").removePrefix("{")}"""
        app(390, 844)
        click(hasText("Projects"))
        click(hasText("Skills"))
        click(hasText("release-notes"))
        click(hasContentDescription("History"))
        click(hasText("Made it"))
        waitForNode(hasText("Just write it."))
        picture("skills-phone-version")
        click(hasText("Back"))
        click(hasText("Done"))
        click(hasText("Edit"))
        type("Instructions", "Mine. ")
        click(hasText("Save"))
        waitForNode(hasText("saved this skill while you were editing", substring = true))
        picture("skills-phone-merge")
        server.docAnswers["PUT /api/skills/release-notes"] = 200 to detail(4, "Theirs and mine.")
        waitForNode(hasText("Save merged")).assertIsDisplayed()
        click(hasText("Save merged"))
        waitForNode(hasText("Version 4", substring = true))
        val sent = server.wrote("PUT", "/api/skills/release-notes")!!
        assertContains(sent, "\"baseVersion\":3")
        assertContains(sent, "Mine. ")
    }

    private fun other() =
        """{"skill":{${summary("deploy-check", 1)},"instructions":"Check it.","files":[{"path":"SKILL.md","content":"x","executable":false}]}}"""

    private fun gate(call: String) = CompletableDeferred<Unit>().also { server.docGates[call] = it }

    private fun ComposeUiTest.gone(text: String) =
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isEmpty() }

    /** What a box holds. */
    private fun ComposeUiTest.typed(box: String): String =
        onAllNodes(hasContentDescription(box) and hasSetTextAction()).onFirst()
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun ComposeUiTest.editing(name: String, words: String) {
        click(hasText("Skills"))
        click(hasText(name))
        click(hasText("Edit"))
        type("Instructions", words)
    }

    /** Clicks another skill's row while the form is up, throwing the typed words away if asked. */
    private fun ComposeUiTest.switchTo(name: String) {
        click(hasText(name))
        waitForIdle()
        if (onAllNodes(hasText("Discard changes?")).fetchSemanticsNodes().isNotEmpty()) click(hasText("Discard"))
    }

    private fun conflictAnswer() = 409 to
        """{"error":"conflict","message":"Someone saved first.","baseVersion":2,${detail(3, "Theirs now.").removePrefix("{")}"""

    /** Saves release-notes on a slow line, then starts editing deploy-check before the answer lands. */
    private fun ComposeUiTest.saveThenEditAnother(answer: Pair<Int, String>) {
        answers()
        server.docAnswers["GET /api/skills/deploy-check"] = 200 to other()
        server.docAnswers["PUT /api/skills/release-notes"] = answer
        server.docAnswers["PUT /api/skills/deploy-check"] = 200 to other()
        val slow = gate("PUT /api/skills/release-notes")
        app(1440, 900)
        editing("release-notes", "First. ")
        click(hasText("Save"))
        switchTo("deploy-check")
        click(hasText("Edit"))
        type("Instructions", "Second. ")
        val reads = server.count("/api/skills")
        slow.complete(Unit)
        waitUntil(timeoutMillis = 10_000) { server.count("/api/skills") > reads || answer.first == 409 }
        Thread.sleep(300)
        waitForIdle()
    }

    @Test
    fun aLateSaveNeverSendsTheNextSkillsWordsToTheLastOne() = runDesktopComposeUiTest(width = 1440, height = 900) {
        saveThenEditAnother(200 to detail(3, "First."))
        waitForNode(hasText("Edit deploy-check"))
        click(hasText("Save"))
        waitUntil(timeoutMillis = 10_000) { server.wrote("PUT", "/api/skills/deploy-check") != null }
        assertContains(server.wrote("PUT", "/api/skills/deploy-check")!!, "Second. ")
    }

    @Test
    fun aLateConflictNeverCoversTheNextSkillsForm() = runDesktopComposeUiTest(width = 1440, height = 900) {
        saveThenEditAnother(conflictAnswer())
        assertTrue(onAllNodes(hasText("saved this skill while you were editing", substring = true)).fetchSemanticsNodes().isEmpty())
        waitForNode(hasText("Edit deploy-check"))
        assertContains(typed("Instructions"), "Second. ")
    }

    @Test
    fun anotherSkillOrANewOneAsksBeforeDroppingWhatWasTyped() = runDesktopComposeUiTest(width = 1440, height = 900) {
        answers()
        server.docAnswers["GET /api/skills/deploy-check"] = 200 to other()
        app(1440, 900)
        editing("release-notes", "Kept. ")
        click(hasText("deploy-check"))
        waitForNode(hasText("Discard changes?"))
        click(hasText("Keep editing"))
        assertContains(typed("Instructions"), "Kept. ")
        click(hasContentDescription("New skill"))
        waitForNode(hasText("Discard changes?"))
        click(hasText("Discard"))
        waitForNode(hasContentDescription("Name of the skill"))
        type("Name of the skill", "half")
        click(hasText("deploy-check"))
        click(hasText("Discard"))
        waitForNode(hasText("Check it.", substring = true))
    }

    @Test
    fun mergedWordsSurviveLeavingThePage() = runDesktopComposeUiTest(width = 1440, height = 900) {
        answers()
        server.docAnswers["PUT /api/skills/release-notes"] = conflictAnswer()
        app(1440, 900)
        editing("release-notes", "Mine. ")
        click(hasText("Save"))
        waitForNode(hasText("saved this skill while you were editing", substring = true))
        type("Merged instructions", "Both of ours. ")
        click(hasText("Waiting on you"))
        gone("saved this skill while you were editing")
        click(hasText("Skills"))
        waitForNode(hasContentDescription("Merged instructions"))
        assertContains(typed("Merged instructions"), "Both of ours. ")
    }

    private fun ComposeUiTest.deletedWhileEditing(width: Int, height: Int) {
        answers()
        app(width, height)
        if (width < 600) click(hasText("Projects"))
        editing("release-notes", "Mine. ")
        server.docAnswers["GET /api/skills/release-notes"] = 404 to """{"error":"not_found"}"""
        server.docAnswers["POST /api/skills"] = 201 to detail(1, "Mine.")
        server.push("skill.updated", """{"name":"release-notes","version":2,"change":"deleted"}""")
        waitForNode(hasText("was deleted while you were editing", substring = true)).assertIsDisplayed()
        picture(if (width < 600) "skills-phone-deleted" else "skills-wide-deleted")
        click(hasText("Save as a new skill"))
        waitForNode(hasText("New skill"))
        assertContains(typed("Instructions"), "Mine. ")
        click(hasText("Save"))
        waitUntil(timeoutMillis = 10_000) { server.wrote("POST", "/api/skills") != null }
        assertContains(server.wrote("POST", "/api/skills")!!, "\"name\":\"release-notes\"")
    }

    @Test
    fun aSkillDeletedWhileItIsEditedSaysSoOnAWideScreen() = runDesktopComposeUiTest(width = 1440, height = 900) {
        deletedWhileEditing(1440, 900)
    }

    @Test
    fun aSkillDeletedWhileItIsEditedSaysSoOnAPhone() = runDesktopComposeUiTest(width = 390, height = 844) {
        deletedWhileEditing(390, 844)
    }

    /** Merged words, then the skill goes, then more typing: all of it goes into the new skill. */
    private fun ComposeUiTest.deletedWhileMerging(width: Int, height: Int) {
        answers()
        server.docAnswers["PUT /api/skills/release-notes"] = conflictAnswer()
        app(width, height)
        if (width < 600) click(hasText("Projects"))
        editing("release-notes", "Mine. ")
        click(hasText("Save"))
        waitForNode(hasText("saved this skill while you were editing", substring = true))
        type("Merged instructions", "Both of ours. ")
        server.docAnswers["GET /api/skills/release-notes"] = 404 to """{"error":"not_found"}"""
        server.push("skill.updated", """{"name":"release-notes","version":3,"change":"deleted"}""")
        waitForNode(hasText("was deleted while you were editing", substring = true))
        waitForIdle()
        assertContains(typed("Instructions"), "Both of ours. ")
        type("Instructions", "Typed after. ")
        click(hasText("Save as a new skill"))
        waitForNode(hasText("New skill"))
        assertContains(typed("Instructions"), "Both of ours. ")
        assertContains(typed("Instructions"), "Typed after. ")
    }

    @Test
    fun wordsTypedAfterAMergeAndADeleteAreKeptOnAWideScreen() = runDesktopComposeUiTest(width = 1440, height = 900) {
        deletedWhileMerging(1440, 900)
    }

    @Test
    fun wordsTypedAfterAMergeAndADeleteAreKeptOnAPhone() = runDesktopComposeUiTest(width = 390, height = 844) {
        deletedWhileMerging(390, 844)
    }

    @Test
    fun nothingCanBeTypedWhileASaveIsOnItsWay() = runDesktopComposeUiTest(width = 1440, height = 900) {
        answers()
        server.docAnswers["PUT /api/skills/release-notes"] = 200 to detail(3, "Mine.")
        val slow = gate("PUT /api/skills/release-notes")
        app(1440, 900)
        editing("release-notes", "Mine. ")
        click(hasText("Save"))
        waitForNode(hasText("Saving…"))
        for (box in listOf("Instructions", "Description", "What changed")) {
            onAllNodes(hasContentDescription(box)).onFirst().assertIsNotEnabled()
        }
        slow.complete(Unit)
        waitForNode(hasText("Version 3", substring = true))
    }

    @Test
    fun backOnTheMergeScreenAsksBeforeDropping() = runDesktopComposeUiTest(width = 1440, height = 900) {
        answers()
        server.docAnswers["PUT /api/skills/release-notes"] = conflictAnswer()
        app(1440, 900)
        editing("release-notes", "Mine. ")
        click(hasText("Save"))
        waitForNode(hasText("saved this skill while you were editing", substring = true))
        click(hasContentDescription("Merged instructions"))
        onAllNodes(hasContentDescription("Merged instructions") and hasSetTextAction()).onFirst().performKeyInput { pressKey(Key.Escape) }
        waitForNode(hasText("Discard changes?"))
    }

    @Test
    fun anOldErrorGoesAfterAGoodRead() = runDesktopComposeUiTest(width = 1440, height = 900) {
        answers()
        app(1440, 900)
        click(hasText("Skills"))
        waitForNode(hasText("release-notes"))
        server.docAnswers["GET /api/skills"] = 500 to """{"error":"internal","message":"Try later."}"""
        server.push("skill.updated", """{"name":"release-notes","version":2,"change":"edited"}""")
        waitForNode(hasText("Couldn't read the skills", substring = true))
        answers()
        server.push("skill.updated", """{"name":"release-notes","version":2,"change":"edited"}""")
        gone("Couldn't read the skills")
    }

    @Test
    fun anAppOpenedOfflineOffersSkillsOnceItConnects() = runDesktopComposeUiTest(width = 1440, height = 900) {
        answers()
        val offline = AtomicBoolean(true)
        val tried = AtomicInteger()
        server.otherHost = { request ->
            if (offline.get()) {
                if (request.url.encodedPath == "/api/skills") tried.incrementAndGet()
                throw IOException("offline")
            }
            null
        }
        val platform = AppPlatform.inMemory(engine = { server.engine() }, sessions = MemorySessionStore(SavedSession("https://dash.test", "key-1", "Test device")))
        setContent { Box(Modifier.size(1440.dp, 900.dp)) { AgentsApp(platform, dark = true, accessibility = AccessibilityPrefs()) } }
        waitUntil(timeoutMillis = 10_000) { tried.get() > 0 }
        waitForIdle()
        offline.set(false)
        waitUntil(timeoutMillis = 30_000) { onAllNodes(hasText("Fixed the unread counts")).fetchSemanticsNodes().isNotEmpty() }
        waitForNode(hasText("Skills"))
    }

    @Test
    fun someoneWhoCantManageASkillSeesNoWayToSwitchRestoreOrDeleteIt() = runDesktopComposeUiTest(width = 1440, height = 900) {
        answers()
        val theirs = detail(2, "Steps.").replace("\"canManage\":true", "\"canManage\":false")
        val old = """"version":1,"description":"The first words.","note":"Made it","savedBy":$sam,"savedAt":"2026-12-01T10:00:00Z","fileCount":1"""
        server.docAnswers["GET /api/skills/release-notes"] = 200 to theirs
        server.docAnswers["GET /api/skills/release-notes/versions"] = 200 to """{"versions":[{$old}],"kept":50}"""
        server.docAnswers["GET /api/skills/release-notes/versions/1"] = 200 to """{"version":{$old,"instructions":"Just write it.","files":[]}}"""
        app(1440, 900)
        click(hasText("Skills"))
        click(hasText("release-notes"))
        waitForNode(hasText("Edit"))
        assertTrue(onAllNodes(hasContentDescription("Delete skill")).fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodes(hasContentDescription("Switch this skill", substring = true)).fetchSemanticsNodes().isEmpty())
        click(hasContentDescription("History"))
        click(hasText("Made it"))
        waitForNode(hasText("Just write it."))
        assertTrue(onAllNodes(hasText("Restore")).fetchSemanticsNodes().isEmpty())
    }
}
