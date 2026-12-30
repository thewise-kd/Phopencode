package io.github.thewisekd.phopencode.feature.chat.ui.composer

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import io.github.thewisekd.phopencode.core.navigation.ChatHandoffPayload
import io.github.thewisekd.phopencode.core.navigation.ChatHandoffStore
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerEvent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerPresenter
import io.github.thewisekd.phopencode.feature.chat.ui.ReceiveHandoff
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
class ComposerHandoffTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `resume waiting for a send cannot consume a new server's offer for the same session`() {
        var generation = 1L
        val store = ChatHandoffStore { generation }
        val composer = object : ComposerPresenter {
            override val state = MutableStateFlow(ready(DRAFT).copy(sending = true))
            override val events = emptyFlow<ComposerEvent>()
            override fun onIntent(intent: ComposerIntent) = error("Wrong generation")
        }
        compose.setContent { ReceiveHandoff(store, "a", composer) }
        compose.runOnIdle {
            generation++
            store.offer("a", ChatHandoffPayload(text = "new"))
            composer.state.value = ready()
        }
        compose.runOnIdle { assertNotNull(store.consume("a")) }
    }

    @Test
    fun `opening and returning consume only this session once, waiting for in-flight sends`() {
        val store = ChatHandoffStore()
        val first = ChatHandoffPayload(text = "one")
        val second = ChatHandoffPayload(text = "two")
        store.offer("a", first)
        store.offer("b", ChatHandoffPayload(text = "other"))
        val intents = mutableListOf<ComposerIntent>()
        val composer = object : ComposerPresenter {
            override val state = MutableStateFlow(ready(DRAFT))
            override val events = emptyFlow<ComposerEvent>()
            override fun onIntent(intent: ComposerIntent) { intents += intent }
        }
        lateinit var nav: NavHostController
        compose.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = "chat") {
                composable("chat") { ReceiveHandoff(store, "a", composer) }
                composable("files") {}
            }
        }
        compose.runOnIdle {
            assertEquals(listOf<ComposerIntent>(ComposerIntent.Handoff(first)), intents)
            nav.navigate("files")
        }
        compose.runOnIdle {
            composer.state.value = ready(DRAFT).copy(sending = true)
            store.offer("a", second)
            nav.popBackStack()
        }
        compose.runOnIdle {
            assertEquals(1, intents.size)
            composer.state.value = ready()
        }
        compose.runOnIdle {
            assertEquals(listOf<ComposerIntent>(ComposerIntent.Handoff(first), ComposerIntent.Handoff(second)), intents)
            assertNull(store.consume("a"))
            assertNotNull(store.consume("b"))
        }
    }
}
