package io.github.thewisekd.phopencode.feature.preview.ui.page

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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
import io.github.thewisekd.phopencode.core.navigation.LegacyChat
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import io.github.thewisekd.phopencode.core.navigation.PreviewRoute
import io.github.thewisekd.phopencode.core.navigation.Route
import io.github.thewisekd.phopencode.core.navigation.SessionsRoute
import io.github.thewisekd.phopencode.core.ui.theme.PhopencodeTheme
import io.github.thewisekd.phopencode.feature.preview.logic.console.ConsoleEntries
import io.github.thewisekd.phopencode.feature.preview.logic.contract.ConsoleLevel
import io.github.thewisekd.phopencode.feature.preview.logic.contract.ConsoleState
import io.github.thewisekd.phopencode.feature.preview.logic.contract.NavigationDecision
import io.github.thewisekd.phopencode.feature.preview.logic.contract.NoticeEvent
import io.github.thewisekd.phopencode.feature.preview.logic.contract.NoticeIntent
import io.github.thewisekd.phopencode.feature.preview.logic.contract.NoticePhase
import io.github.thewisekd.phopencode.feature.preview.logic.contract.NoticePresenter
import io.github.thewisekd.phopencode.feature.preview.logic.contract.NoticeState
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PageEvent
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PageIntent
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PagePresenter
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PortsEvent
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PortsIntent
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PortsPresenter
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PortsState
import io.github.thewisekd.phopencode.feature.preview.ui.PreviewChat
import io.github.thewisekd.phopencode.feature.preview.ui.page.console.ConsoleTags
import io.github.thewisekd.phopencode.feature.preview.ui.previewGraph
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
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en-h900dp")
class PreviewChatTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var nav: NavHostController
    private var generation = 1L
    private val store = ChatHandoffStore { generation }
    private val chat = ChatRoute.Chat("active", skillId = "skill")
    private val list = SessionsRoute.SessionList()
    private val console = ConsoleState(listOf(
        ConsoleEntries.message(ConsoleLevel.Log, "other", null, null),
        ConsoleEntries.httpError("https://example.invalid/app.js?token=private", 404, "missing"),
    ))

    @After fun stop() = stopKoin()

    private fun open(vararg routes: Route) {
        startKoin {
            modules(module {
                single { store }
                factory<NoticePresenter> { object : NoticePresenter {
                    override val state = MutableStateFlow(NoticeState(phase = NoticePhase.Hidden))
                    override val events = emptyFlow<NoticeEvent>()
                    override fun onIntent(intent: NoticeIntent) = Unit
                } }
                factory<PortsPresenter> { object : PortsPresenter {
                    override val state = MutableStateFlow(PortsState())
                    override val events = emptyFlow<PortsEvent>()
                    override fun onIntent(intent: PortsIntent) = Unit
                } }
                factory<PagePresenter> { object : PagePresenter {
                    override val state = MutableStateFlow(opening.copy(console = console))
                    override val events = emptyFlow<PageEvent>()
                    override fun onIntent(intent: PageIntent) = Unit
                    override fun decide(url: String) = NavigationDecision.Refuse
                } }
            })
        }
        compose.setContent {
            PhopencodeTheme {
                nav = rememberNavController()
                NavHost(nav, startDestination = list) {
                    composable<SessionsRoute.SessionList> {}
                    composable<ChatRoute.Chat> {}
                    composable<LegacyChat> {}
                    previewGraph(nav)
                }
            }
        }
        routes.forEach { route -> compose.runOnIdle { nav.navigate(route) } }
        compose.waitForIdle()
    }

    @Test fun `only the selected entry goes to the nearest chat through the picker`() {
        send("Send screenshot to chat", "Send to chat", "Could not capture the preview. Try again.")
    }

    @Test fun `a restored chat above a modern chat receives the preview through the picker`() {
        open(chat)
        compose.runOnIdle { nav.navigate(LegacyChat("restored")) }
        val target = compose.runOnIdle { nav.currentBackStackEntry }
        compose.runOnIdle { nav.navigate(PreviewRoute.Ports) }
        compose.runOnIdle { nav.navigate(pageRoute) }

        compose.onNodeWithTag(ConsoleTags.BUTTON).performClick()
        compose.onNodeWithTag(ConsoleTags.send(0)).assertIsDisplayed().performClick()

        compose.runOnIdle { assertSame(target, nav.currentBackStackEntry) }
        assertTrue("other" in requireNotNull(store.consume("restored")?.text))
        assertNull(store.consume(chat.sessionId))
    }

    @Test @Config(qualifiers = "tr-h900dp")
    fun `actions and screenshot failure speak Turkish`() {
        send("Ekran görüntüsünü sohbete gönder", "Sohbete gönder", "Önizlemenin ekran görüntüsü alınamadı. Tekrar deneyin.")
    }

    private fun send(screenshot: String, action: String, failure: String) {
        open(ChatRoute.Chat("old"), chat, PreviewRoute.Ports, pageRoute)
        compose.onNodeWithContentDescription(screenshot).assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithText(failure).assertIsDisplayed()
        assertNull(store.consume(chat.sessionId))
        compose.onNodeWithTag(ConsoleTags.BUTTON).performClick()
        compose.onNodeWithTag(ConsoleTags.send(0)).assertIsDisplayed()
        compose.onNodeWithTag(ConsoleTags.send(1)).assertContentDescriptionEquals(action).assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        compose.runOnIdle { assertEquals(chat, nav.currentBackStackEntry!!.toRoute<ChatRoute.Chat>()) }
        val text = requireNotNull(store.consume(chat.sessionId)?.text)
        assertTrue("Error / HttpError" in text && "HTTP 404 missing" in text && "app.js" in text)
        assertFalse("private" in text || "other" in text)
        assertNull(store.consume("old"))
    }

    @Test fun `opening from session list does not reach through it to an older chat`() {
        open(chat, list, PreviewRoute.Ports, pageRoute)
        compose.onNodeWithTag(PageTags.SCREENSHOT).assertDoesNotExist()
        compose.onNodeWithTag(ConsoleTags.BUTTON).performClick()
        compose.onNodeWithTag(ConsoleTags.entry(0)).assertIsDisplayed()
        compose.onNodeWithTag(ConsoleTags.send(0)).assertDoesNotExist()
    }

    @Test fun `changing connections cannot rebind an open page to the new server`() {
        open(chat, pageRoute)
        compose.onNodeWithTag(ConsoleTags.BUTTON).performClick()
        compose.onNodeWithTag(ConsoleTags.send(0)).assertIsDisplayed()
        compose.runOnIdle { generation++ }
        compose.onNodeWithTag(ConsoleTags.send(0)).performClick()
        compose.runOnIdle { assertEquals(pageRoute, nav.currentBackStackEntry!!.toRoute<PreviewRoute.Page>()) }
        assertNull(store.consume(chat.sessionId))
    }

    @Test fun `late image never pops a different page with the same route`() {
        open(chat, pageRoute)
        compose.runOnIdle {
            val first = nav.currentBackStackEntry!!
            val target = PreviewChat(store, nav.previousBackStackEntry)
            nav.navigate(pageRoute)
            val image = PendingImage(byteArrayOf(1), "image/jpeg", "preview.jpg")
            assertFalse(target.send(nav, first, ChatHandoffPayload(image = image)))
            assertTrue(image.bytes.isEmpty())
            assertEquals(first.id, nav.previousBackStackEntry?.id)
        }
        assertNull(store.consume(chat.sessionId))
    }

    @Test fun `a completed capture transfers ownership and returns to the original chat`() {
        open(chat, pageRoute)
        compose.runOnIdle {
            val page = nav.currentBackStackEntry!!
            val target = PreviewChat(store, nav.previousBackStackEntry)
            val image = PendingImage(byteArrayOf(1, 2), "image/jpeg", "preview.jpg")
            assertTrue(target.send(nav, page, ChatHandoffPayload(image = image)))
            assertTrue(image.bytes.isEmpty())
            assertEquals(chat, nav.currentBackStackEntry!!.toRoute<ChatRoute.Chat>())
        }
        requireNotNull(store.consume(chat.sessionId)?.image).use { image ->
            assertContentEquals(byteArrayOf(1, 2), image.bytes)
        }
    }
}
