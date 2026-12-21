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
    }
}
