package io.github.thewisekd.phopencode.feature.files.ui.viewer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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
import io.github.thewisekd.phopencode.core.navigation.ChatSnippets
import io.github.thewisekd.phopencode.core.navigation.FilesRoute
import io.github.thewisekd.phopencode.core.navigation.LegacyChat
import io.github.thewisekd.phopencode.core.navigation.Route
import io.github.thewisekd.phopencode.core.navigation.SessionsRoute
import io.github.thewisekd.phopencode.feature.files.logic.contract.ViewerContent
import io.github.thewisekd.phopencode.feature.files.logic.contract.ViewerEvent
import io.github.thewisekd.phopencode.feature.files.logic.contract.ViewerIntent
import io.github.thewisekd.phopencode.feature.files.logic.contract.ViewerPresenter
import io.github.thewisekd.phopencode.feature.files.ui.assertAccessible
import io.github.thewisekd.phopencode.feature.files.ui.filesGraph
import io.github.thewisekd.phopencode.feature.files.ui.setThemedAt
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en")
class ViewerHandoffTest {
    @get:Rule
    val compose = createComposeRule()

    private var generation = 1L
    private val store = ChatHandoffStore { generation }
    private val chat = ChatRoute.Chat("active", skillId = "skill")
    private lateinit var nav: NavHostController

    @After
    fun stopDi() = stopKoin()

    private fun host(content: ViewerContent = ViewerContent.Text("example"), bindStore: Boolean = true) {
        startKoin {
            modules(module {
                if (bindStore) single { store }
                factory<ViewerPresenter> { (route: FilesRoute.Viewer) ->
                    object : ViewerPresenter {
                        override val state = MutableStateFlow(loaded(route.path, content).copy(line = route.line))
                        override val events = emptyFlow<ViewerEvent>()
                        override fun onIntent(intent: ViewerIntent) = Unit
                    }
                }
            })
        }
        compose.setThemedAt {
            nav = rememberNavController()
            Box(Modifier.width(320.dp)) {
                NavHost(nav, startDestination = SessionsRoute.SessionList(ROOT)) {
                    composable<SessionsRoute.SessionList> {}
                    composable<ChatRoute.Chat> {}
                    composable<LegacyChat> {}
                    composable<ChatRoute.TokenUsage> {}
                    filesGraph(nav)
                }
            }
        }
    }

    private fun open(vararg routes: Route) {
        routes.forEach { route -> compose.runOnIdle { nav.navigate(route) } }
        compose.waitForIdle()
    }

    private fun send(label: String = "Send to chat") {
        compose.assertAccessible()
        compose.onNodeWithContentDescription(label).assertIsDisplayed().assertHasClickAction()
            .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        compose.waitForIdle()
    }

    @Test
    fun `the requested line goes only to the nearest existing chat across intervening entries`() {
        host(ViewerContent.Text("first\r\nselected ``` line\r\nthird"))
        open(ChatRoute.Chat("older"), chat)
        val target = compose.runOnIdle { nav.currentBackStackEntry }
        open(ChatRoute.TokenUsage(chat.sessionId), routeOf("$ROOT/$CODE_PATH", line = 2))

        send()

        compose.runOnIdle { assertSame(target, nav.currentBackStackEntry) }
        val payload = assertNotNull(store.consume(chat.sessionId))
        assertEquals(CODE_PATH, payload.filePath)
        assertEquals(ChatSnippets.file(CODE_PATH, "selected ``` line", line = 2), payload.text)
        assertNull(store.consume("older"))
        assertNull(store.consume(chat.sessionId))
    }

    @Test
    fun `a restored chat alone can receive a file`() {
        host()
        compose.runOnIdle { nav.navigate(LegacyChat("restored")) }
        val target = compose.runOnIdle { nav.currentBackStackEntry }
        open(routeOf(CODE_PATH))

        send()

        compose.runOnIdle { assertSame(target, nav.currentBackStackEntry) }
        assertEquals(CODE_PATH, store.consume("restored")?.filePath)
    }

    @Test
    fun `a mixed stack returns to the nearest chat in either route order`() {
        host()
        open(chat)
        compose.runOnIdle { nav.navigate(LegacyChat("restored")) }
        val restored = compose.runOnIdle { nav.currentBackStackEntry }
        open(ChatRoute.TokenUsage("restored"), routeOf(CODE_PATH))

        send()

        compose.runOnIdle { assertSame(restored, nav.currentBackStackEntry) }
        assertEquals(CODE_PATH, store.consume("restored")?.filePath)
        assertNull(store.consume(chat.sessionId))

        open(chat)
        val modern = compose.runOnIdle { nav.currentBackStackEntry }
        open(routeOf(CODE_PATH))
        send()

        compose.runOnIdle { assertSame(modern, nav.currentBackStackEntry) }
        assertEquals(CODE_PATH, store.consume(chat.sessionId)?.filePath)
        assertNull(store.consume("restored"))
    }

    @Test
    @Config(qualifiers = "tr")
    fun `Turkish file action adds a bounded excerpt even without a search line`() {
        val text = "ağ".repeat(5000)
        host(ViewerContent.Text(text))
        open(chat, routeOf(CODE_PATH))

        send("Sohbete gönder")

        compose.runOnIdle { assertEquals(chat, nav.currentBackStackEntry?.toRoute<ChatRoute.Chat>()) }
        val payload = assertNotNull(store.consume(chat.sessionId))
        assertEquals(CODE_PATH, payload.filePath)
        val snippet = assertNotNull(payload.text)
        assertEquals(ChatSnippets.file(CODE_PATH, text), snippet)
        assertTrue(snippet.encodeToByteArray().size <= ChatHandoffPayload.MAX_TEXT_BYTES)
    }

    @Test
    fun `a binary file attaches only its path`() {
        host(ViewerContent.Binary(2048))
        open(chat, routeOf("bin/file"))
        send()
        val payload = assertNotNull(store.consume(chat.sessionId))
        assertEquals("bin/file", payload.filePath)
        assertNull(payload.text)
        assertNull(payload.image)
    }

    @Test
    fun `no action from the session list or for paths outside the project`() {
        host()
        open(routeOf(CODE_PATH))
        compose.onNodeWithContentDescription("Send to chat").assertDoesNotExist()
        open(chat, routeOf("$ROOT/../private"))
        compose.onNodeWithContentDescription("Send to chat").assertDoesNotExist()
    }

    @Test
    fun `a file under an external root opens without edit or handoff even above an active chat`() {
        host()
        open(chat, FilesRoute.Viewer("/srv", "/srv/other/main.kt", readOnly = true))

        compose.onNodeWithTag(ViewerTags.CODE).assertIsDisplayed()
        compose.onNodeWithTag(ViewerTags.EDIT).assertDoesNotExist()
        compose.onNodeWithContentDescription("Send to chat").assertDoesNotExist()
        assertNull(store.consume(chat.sessionId))
    }

    @Test
    fun `a host without the optional binding has no action`() {
        host(bindStore = false)
        open(chat, routeOf(CODE_PATH))
        compose.onNodeWithContentDescription("Send to chat").assertDoesNotExist()
    }

    @Test
    fun `a changed generation rejects the old viewer without popping or replacing newer data`() {
        host()
        val route = routeOf(CODE_PATH)
        open(chat, route)
        compose.onNodeWithContentDescription("Send to chat").assertIsDisplayed()
        generation++
        val newer = ChatHandoffPayload(text = "new draft")
        assertTrue(store.offer(chat.sessionId, newer))

        compose.onNodeWithContentDescription("Send to chat").performClick()

        compose.runOnIdle { assertEquals(route, nav.currentBackStackEntry?.toRoute<FilesRoute.Viewer>()) }
        assertSame(newer, store.consume(chat.sessionId))
    }

    @Test
    fun `a covered viewer cannot acquire a fresh scope after a wipe`() {
        host()
        open(chat, routeOf(CODE_PATH))
        compose.onNodeWithContentDescription("Send to chat").assertIsDisplayed()
        open(ChatRoute.TokenUsage(chat.sessionId))
        store.clear()
        compose.runOnIdle { nav.popBackStack() }
        compose.onNodeWithContentDescription("Send to chat").assertDoesNotExist()
    }
}
