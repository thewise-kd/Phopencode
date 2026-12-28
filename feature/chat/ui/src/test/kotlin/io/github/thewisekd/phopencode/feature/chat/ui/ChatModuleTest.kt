package io.github.thewisekd.phopencode.feature.chat.ui

import androidx.lifecycle.SavedStateHandle
import io.github.thewisekd.phopencode.core.model.SessionId
import io.github.thewisekd.phopencode.core.navigation.ChatRoute
import io.github.thewisekd.phopencode.core.remote.connection.ConnectionManager
import io.github.thewisekd.phopencode.core.remote.connection.OpencodeClientFactory
import io.github.thewisekd.phopencode.core.remote.connection.ServerResolver
import io.github.thewisekd.phopencode.core.remote.connection.ServerTools
import io.github.thewisekd.phopencode.core.ssh.api.SshConnector
import io.github.thewisekd.phopencode.core.storage_api.KnownHostsStore
import io.github.thewisekd.phopencode.core.storage_api.SecretStore
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatSession
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerPresenter
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerState
import io.github.thewisekd.phopencode.feature.chat.logic.interaction.contract.PromptAttachment
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.Koin
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** An implementation that fails every call; the idle manager below never makes one. */
private inline fun <reified T : Any> unused(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        error("Not used: ${method.name}")
    } as T

/** A manager that is never told to connect, as the app's is before the user picks a server. */
private fun idleConnection(scope: CoroutineScope) = ConnectionManager(
    connector = unused<SshConnector>(),
    secrets = unused<SecretStore>(),
    knownHosts = unused<KnownHostsStore>(),
    servers = ServerResolver(unused<SecretStore>(), unused<ServerTools>()),
    clients = OpencodeClientFactory { _, _, _ -> error("Not used") },
    scope = scope,
)

/**
 * `chatModule` builds the destination's session and composer from the parameters `ChatGraph` passes,
 * forwarding an optional `skillId` on `ChatRoute.Chat` to the composer's initial attachments.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en")
class ChatModuleTest {
    private val appScope = CoroutineScope(Job())
    private val screenScope = CoroutineScope(Job())

    private fun koin(): Koin = startKoin {
        modules(
            chatModule,
            module { single { idleConnection(appScope) } },
        )
    }.koin

    @After
    fun stop() {
        stopKoin()
        appScope.cancel()
        screenScope.cancel()
    }

    @Test
    fun `composer built for a chat route with a skill starts with that skill attached`() {
        val koin = koin()
        val route = ChatRoute.Chat(sessionId = "ses_1", skillId = "review")

        val session = koin.get<ChatSession> { parametersOf(route, screenScope) }
        val composer = koin.get<ComposerPresenter> { parametersOf(route, screenScope, session, SavedStateHandle()) }

        assertEquals(SessionId("ses_1"), session.sessionId)
        assertEquals(ComposerState(attachments = listOf(PromptAttachment.Skill("review"))), composer.state.value)
    }

    @Test
    fun `a detached skill stays dismissed only for the restored entry, even with no history`() {
        val koin = koin()
        val route = ChatRoute.Chat("ses_1", skillId = "review")
        fun recreate(saved: SavedStateHandle): ComposerPresenter {
            val session = koin.get<ChatSession> { parametersOf(route, screenScope) }
            return koin.get { parametersOf(route, screenScope, session, saved) }
        }

        val entry = SavedStateHandle()
        val skill = PromptAttachment.Skill("review")
        val first = recreate(entry)
        assertEquals(listOf<PromptAttachment>(skill), first.state.value.attachments)
        first.onIntent(ComposerIntent.Detach(skill))

        val restored = SavedStateHandle(entry.keys().associateWith { entry.get<Any?>(it) })
        assertEquals(ComposerState(), recreate(restored).state.value)
        assertEquals(listOf<PromptAttachment>(skill), recreate(SavedStateHandle()).state.value.attachments)
    }

    @Test
    fun `composer built for a chat route without a skill or with a blank skill starts empty`() {
        val koin = koin()
        for (route in listOf(ChatRoute.Chat(sessionId = "ses_1"), ChatRoute.Chat(sessionId = "ses_1", skillId = "   "))) {
            val session = koin.get<ChatSession> { parametersOf(route, screenScope) }
            val composer = koin.get<ComposerPresenter> { parametersOf(route, screenScope, session, SavedStateHandle()) }

            assertEquals(ComposerState(), composer.state.value)
        }
    }
}
