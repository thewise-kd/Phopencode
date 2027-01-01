package io.github.thewisekd.phopencode.feature.git.ui.diff

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import io.github.thewisekd.phopencode.core.navigation.ChatHandoffPayload
import io.github.thewisekd.phopencode.core.navigation.ChatHandoffStore
import io.github.thewisekd.phopencode.core.navigation.ChatRoute
import io.github.thewisekd.phopencode.core.navigation.GitRoute
import io.github.thewisekd.phopencode.core.navigation.LegacyChat
import io.github.thewisekd.phopencode.core.navigation.SessionsRoute
import io.github.thewisekd.phopencode.core.ui.theme.PhopencodeTheme
import io.github.thewisekd.phopencode.feature.git.logic.contract.DiffContent
import io.github.thewisekd.phopencode.feature.git.logic.contract.DiffEvent
import io.github.thewisekd.phopencode.feature.git.logic.contract.DiffIntent
import io.github.thewisekd.phopencode.feature.git.logic.contract.DiffPresenter
import io.github.thewisekd.phopencode.feature.git.logic.contract.DiffState
import io.github.thewisekd.phopencode.feature.git.logic.contract.StatusEvent
import io.github.thewisekd.phopencode.feature.git.logic.contract.StatusIntent
import io.github.thewisekd.phopencode.feature.git.logic.contract.StatusPresenter
import io.github.thewisekd.phopencode.feature.git.logic.contract.StatusState
import io.github.thewisekd.phopencode.feature.git.ui.gitGraph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en-w320dp-h480dp")
class DiffHandoffTest {
    @get:Rule val compose = createComposeRule()

    private val chat = ChatRoute.Chat("active", skillId = "skill")
    private var generation = 1L
    private val store = ChatHandoffStore { generation }
    private val state = MutableStateFlow(loaded(fileDiff()))
    private lateinit var nav: NavHostController

    private fun open(vararg routes: Any, bindStore: Boolean = true) {
        startKoin {
            modules(module {
                if (bindStore) single { store }
                factory<StatusPresenter> {
                    object : StatusPresenter {
                        override val state = MutableStateFlow(StatusState(ROOT))
                        override val events = emptyFlow<StatusEvent>()
                        override fun onIntent(intent: StatusIntent) = Unit
                    }
                }
                factory<DiffPresenter> {
                    object : DiffPresenter {
                        override val state = this@DiffHandoffTest.state
                        override val events = emptyFlow<DiffEvent>()
                        override fun onIntent(intent: DiffIntent) = Unit
                    }
                }
            })
        }
        compose.setContent {
            PhopencodeTheme {
                nav = rememberNavController()
                NavHost(nav, startDestination = SessionsRoute.SessionList()) {
                    composable<SessionsRoute.SessionList> {}
                    composable<ChatRoute.Chat> {}
                    composable<LegacyChat> {}
                    gitGraph(nav)
                }
            }
        }
        routes.forEach { route -> compose.runOnIdle { nav.navigate(route) } }
        compose.waitForIdle()
    }

    @After fun stopDi() = stopKoin()

    @Test
    fun `file action returns to the nearest existing chat with all hunks and a relative path`() {
        state.value = loaded(fileDiff().copy(path = "$ROOT/$FILE"))
        open(ChatRoute.Chat("older"), chat, GitRoute.Status(ROOT), WORKING_ROUTE)
        val entry = compose.runOnIdle { nav.getBackStackEntry<ChatRoute.Chat>().id }
        assertNull(store.consume(chat.sessionId))
        compose.scrollListTo(DiffTags.SEND_FILE).assertIsDisplayed().assertTextEquals("Send to chat")
            .assertContentDescriptionEquals("Send file diff to chat")
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()

        assertEquals(entry, compose.runOnIdle { nav.currentBackStackEntry!!.id })
        assertNull(store.consume("older"))
        val payload = assertNotNull(store.consume(chat.sessionId))
        assertEquals(FILE, payload.filePath)
        val text = assertNotNull(payload.text)
        assertTrue(text.startsWith("```diff\nDiff: $FILE\n@@ -1,3 +1,4 @@ fun main()\n package demo\n-val a = 1\n+val a = 2"))
        assertTrue("@@ -40,1 +41,1 @@\n-end\n\\ No newline at end of file\n+end" in text)
    }

    @Test
    fun `a subfolder project receives the path relative to that folder in the attachment and snippet`() {
        val route = WORKING_ROUTE.copy(directory = "$ROOT/app/", path = "app/$FILE")
        state.value = loaded(fileDiff().copy(path = route.path), route)
        open(chat, GitRoute.Status(route.directory), route)
        compose.scrollListTo(DiffTags.SEND_FILE).performClick()

        val payload = assertNotNull(store.consume(chat.sessionId))
        assertEquals(FILE, payload.filePath)
        assertTrue(assertNotNull(payload.text).startsWith("```diff\nDiff: $FILE\n"))
    }

    @Test
    fun `a commit diff in a sibling with the same prefix has no file or hunk action`() {
        val route = COMMIT_ROUTE.copy(directory = "$ROOT/app", path = "app-other/$FILE")
        state.value = loaded(fileDiff().copy(path = route.path), route)
        open(chat, route)
        assertNoActions()
    }

    @Test
    fun `a restored chat above a modern chat receives the hunk and is popped back to`() {
        val restored = LegacyChat("restored")
        open(chat, restored, GitRoute.Status(ROOT), WORKING_ROUTE)
        val entry = compose.runOnIdle { nav.getBackStackEntry<LegacyChat>().id }
        compose.scrollListTo(DiffTags.sendHunk(0)).performClick()

        assertEquals(entry, compose.runOnIdle { nav.currentBackStackEntry!!.id })
        assertNull(store.consume(chat.sessionId))
        assertEquals(FILE, store.consume(restored.sessionId)?.filePath)
    }

    @Test
    fun `a modern chat above a restored chat receives the file`() {
        val restored = LegacyChat("restored")
        open(restored, chat, WORKING_ROUTE)
        compose.scrollListTo(DiffTags.SEND_FILE).performClick()

        assertEquals(chat, compose.runOnIdle { nav.currentBackStackEntry!!.toRoute<ChatRoute.Chat>() })
        assertNull(store.consume(restored.sessionId))
        assertEquals(FILE, store.consume(chat.sessionId)?.filePath)
    }

    @Test
    @Config(qualifiers = "tr-w320dp-h480dp")
    fun `Turkish commit hunk action transfers only that hunk within the byte limit`() {
        val long = SAMPLE_HUNKS.last().copy(lines = listOf(added("ş".repeat(6000), 41)))
        state.value = loaded(fileDiff(DiffContent.Text(listOf(SAMPLE_HUNKS.first(), long))), COMMIT_ROUTE)
        open(chat, COMMIT_ROUTE)
        compose.scrollListTo(DiffTags.SEND_FILE).assertTextEquals("Sohbete gönder")
        compose.scrollListTo(DiffTags.sendHunk(1)).assertTextEquals("Sohbete gönder")
            .assertContentDescriptionEquals("41. satırdaki değişikliği sohbete gönder")
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()

        assertEquals(chat, compose.runOnIdle { nav.currentBackStackEntry!!.toRoute<ChatRoute.Chat>() })
        val payload = assertNotNull(store.consume(chat.sessionId))
        assertEquals(FILE, payload.filePath)
        val text = assertNotNull(payload.text)
        assertTrue(text.startsWith("```diff\nDiff: $FILE\n@@ -40,1 +41,1 @@\n+ş"))
        assertFalse("main()" in text)
        assertTrue(text.endsWith("…\n```"))
        assertTrue(text.encodeToByteArray().size <= ChatHandoffPayload.MAX_TEXT_BYTES)
    }

    @Test
    fun `without a chat there are no actions`() {
        open(GitRoute.Status(ROOT), WORKING_ROUTE)
        assertNoActions()
    }

    @Test
    fun `missing store leaves the diff usable without actions`() {
        open(chat, WORKING_ROUTE, bindStore = false)
        assertNoActions()
    }

    @Test
    fun `opening Git from a session list cannot reach a chat below that list`() {
        open(chat, SessionsRoute.SessionList(ROOT), GitRoute.Status(ROOT), WORKING_ROUTE)
        assertNoActions()
    }

    @Test
    fun `opening a diff after changing servers in status cannot rebind that chat`() {
        open(chat, GitRoute.Status(ROOT))
        generation++
        compose.runOnIdle { nav.navigate(WORKING_ROUTE) }
        assertNoActions()
    }

    @Test
    fun `a relative path without a known work tree has no actions`() {
        state.value = loaded(fileDiff()).copy(workTreeRoot = null)
        open(chat, WORKING_ROUTE)
        assertNoActions()
    }

    @Test
    fun `paths outside the project cannot be sent`() {
        state.value = loaded(fileDiff().copy(path = "/elsewhere/$FILE"))
        open(chat, WORKING_ROUTE)
        assertNoActions()
    }

    @Test
    fun `a generation change rejects the stale diff without popping or replacing a newer offer`() {
        open(chat, WORKING_ROUTE)
        val action = compose.scrollListTo(DiffTags.SEND_FILE).assertIsDisplayed()
        generation++
        store.offer(chat.sessionId, ChatHandoffPayload(text = "new"))
        action.performClick()
        assertEquals(WORKING_ROUTE, compose.runOnIdle { nav.currentBackStackEntry!!.toRoute<GitRoute.FileDiff>() })
        assertEquals("new", store.consume(chat.sessionId)?.text)
    }

    private fun assertNoActions() {
        compose.scrollListTo(DiffTags.PATH).assertIsDisplayed()
        compose.onNodeWithTag(DiffTags.SEND_FILE).assertDoesNotExist()
        compose.scrollListTo(DiffTags.hunk(0)).assertIsDisplayed()
        compose.onNodeWithTag(DiffTags.sendHunk(0)).assertDoesNotExist()
    }
}
