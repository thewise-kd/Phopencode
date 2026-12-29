package io.github.thewisekd.phopencode.feature.connect.ui.serverform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import io.github.thewisekd.phopencode.core.model.PortKnockProtocol
import io.github.thewisekd.phopencode.core.navigation.ConnectRoute
import io.github.thewisekd.phopencode.feature.connect.logic.contract.KnockForm
import io.github.thewisekd.phopencode.feature.connect.logic.contract.KnockStepInput
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerFormAuthMethod
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerFormError
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerFormIntent
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerFormState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A made-up passwordLabel, only to look for it on screen. */
private const val TYPED_PASSWORD_TEXT = "test-only-secret-42"

/** Level 36 has no arm64 Linux runtime, so the Pi passes 26 only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en")
class ServerFormScreenBehaviorTest {
    @get:Rule
    val compose = createComposeRule()

    private val intents = mutableListOf<ServerFormIntent>()

    private fun setForm(state: ServerFormState, route: ConnectRoute.ServerForm = NEW_SERVER) =
        compose.setForm({ state }, route) { intents += it }

    private val isPassword = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)

    /** A node that shows [text]: in a text node, or as a text field's displayed text. */
    private fun showsText(text: String) = SemanticsMatcher("shows text containing the given value") { node ->
        val shown = node.config.getOrElse(SemanticsProperties.Text) { emptyList() } +
            listOfNotNull(node.config.getOrNull(SemanticsProperties.EditableText))
        shown.any { it.text.contains(text) }
    }

    @Test
    fun `the root keeps the placeholder tag of its route`() {
        val route = ConnectRoute.ServerForm(serverId = "server-1")
        setForm(loadedState(isNew = false), route)

        compose.onNodeWithTag("placeholder:$route").assertExists()
    }

    @Test
    fun `typing in each field sends its intent`() {
        // The text fields show what the state holds, so the state follows the intents as a presenter's does.
        var state by mutableStateOf(loadedState().copy(port = ""))
        compose.setForm({ state }) { intent ->
            intents += intent
            state = when (intent) {
                is ServerFormIntent.NameChanged -> state.copy(name = intent.name)
                is ServerFormIntent.HostChanged -> state.copy(host = intent.host)
                is ServerFormIntent.PortChanged -> state.copy(port = intent.port)
                is ServerFormIntent.UsernameChanged -> state.copy(username = intent.username)
                else -> state
            }
        }

        compose.onNodeWithTag(ServerFormTags.NAME).performTextInput("Lab")
        compose.onNodeWithTag(ServerFormTags.HOST).performTextInput("server.example.invalid")
        compose.onNodeWithTag(ServerFormTags.PORT).performTextInput("2222")
        compose.onNodeWithTag(ServerFormTags.USERNAME).performTextInput("tester")

        assertEquals(
            listOf(
                ServerFormIntent.NameChanged("Lab"),
                ServerFormIntent.HostChanged("server.example.invalid"),
                ServerFormIntent.PortChanged("2222"),
                ServerFormIntent.UsernameChanged("tester"),
            ),
            intents,
        )
    }

    @Test
    fun `the opencode port field shows the saved port and sends what is typed`() {
        var state by mutableStateOf(loadedState(isNew = false).copy(opencodePort = "4096"))
        compose.setForm({ state }) { intent ->
            intents += intent
            if (intent is ServerFormIntent.OpencodePortChanged) state = state.copy(opencodePort = intent.port)
        }

        compose.onNodeWithTag(ServerFormTags.OPENCODE_PORT).performScrollTo().assert(showsText("4096"))
        compose.onNodeWithTag(ServerFormTags.OPENCODE_PORT).performTextClearance()
        compose.onNodeWithTag(ServerFormTags.OPENCODE_PORT).performTextInput("5000")

        assertEquals(
            listOf<ServerFormIntent>(ServerFormIntent.OpencodePortChanged(""), ServerFormIntent.OpencodePortChanged("5000")),
            intents,
        )
        compose.onNodeWithTag(ServerFormTags.OPENCODE_PORT).assert(showsText("5000"))
    }

    @Test
    fun `knocking starts off and edits send both ordered sequences and delays without revealing ports`() {
        var state by mutableStateOf(loadedState())
        compose.setForm({ state }) { intent ->
            intents += intent
            if (intent is ServerFormIntent.KnockChanged) state = state.copy(knock = intent.knock)
        }
        val header = compose.onNodeWithText("Port knocking (knockd)")
        header.performScrollTo().assertTouchSizeIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed")).performClick()
        val toggle = compose.onNodeWithTag(ServerFormTags.KNOCK_SWITCH)
        toggle.performScrollTo().assertTouchSizeIsAtLeast(48.dp).assertIsOff().performClick()
        assertEquals(ServerFormIntent.KnockChanged(KnockForm(enabled = true)), intents.single())
        compose.onNodeWithContentDescription("Remove open step 1").assertDoesNotExist()
        val first = compose.onNodeWithTag(ServerFormTags.knockPort(open = true, index = 0))
        first.performScrollTo().assertTouchSizeIsAtLeast(48.dp).performTextInput("52001")
        first.assert(isPassword).assert(showsText("•••••"))
        compose.onAllNodes(showsText("52001"), useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithContentDescription("Open step 1: TCP").assertIsSelected()
        val udp = compose.onNodeWithContentDescription("Open step 1: UDP")
        udp.performScrollTo().assertTouchSizeIsAtLeast(48.dp).performClick()
        udp.assertIsSelected()
        compose.onNodeWithText("Add open step").performScrollTo().assertTouchSizeIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag(ServerFormTags.knockPort(open = true, index = 1)).performScrollTo().performTextInput("52002")
        compose.onNodeWithText("Add close step").performScrollTo().assertTouchSizeIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag(ServerFormTags.knockPort(open = false, index = 0)).performScrollTo().performTextInput("52003")
        compose.onNodeWithContentDescription("Close step 1: UDP").performScrollTo().performClick()
        compose.onNodeWithTag(ServerFormTags.KNOCK_STEP_DELAY).performScrollTo().assert(showsText("150"))
            .performTextReplacement("0")
        compose.onNodeWithTag(ServerFormTags.KNOCK_POST_DELAY).performScrollTo().assert(showsText("400"))
            .performTextReplacement("5000")
        val second = KnockStepInput("52002")
        val edited = KnockForm(
            enabled = true,
            openSteps = listOf(KnockStepInput("52001", PortKnockProtocol.UDP), second),
            closeSteps = listOf(KnockStepInput("52003", PortKnockProtocol.UDP)),
            stepDelayMillis = "0",
            postKnockDelayMillis = "5000",
        )
        assertEquals(ServerFormIntent.KnockChanged(edited), intents.last())
        header.performScrollTo().performClick()
        first.assertDoesNotExist()
        assertEquals(edited, state.knock)
        header.performScrollTo().performClick()
        compose.onNodeWithContentDescription("Remove open step 1").performScrollTo().assertTouchSizeIsAtLeast(48.dp)
            .performClick()
        compose.onNodeWithContentDescription("Remove close step 1").performScrollTo().performClick()
        assertEquals(edited.copy(openSteps = listOf(second), closeSteps = emptyList()), state.knock)
        toggle.performScrollTo().assertIsOn().performClick()
        first.assertDoesNotExist()
        assertEquals(false, state.knock.enabled)
    }

    @Test
    fun `both saved sequences stop at eight steps and the editor locks during save`() {
        val steps = List(8) { KnockStepInput("51000", PortKnockProtocol.UDP) }
        val knock = KnockForm(enabled = true, openSteps = steps, closeSteps = steps)
        var state by mutableStateOf(loadedState(isNew = false).copy(knock = knock))
        compose.setForm({ state })
        compose.onNodeWithText("Port knocking (knockd)").performScrollTo().performClick()
        compose.onNodeWithTag(ServerFormTags.KNOCK_SWITCH).assertIsOn()
        compose.onNodeWithContentDescription("Open step 8: UDP").assertIsSelected()
        compose.onNodeWithText("Add open step").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Close step 8: UDP").assertIsSelected()
        compose.onNodeWithText("Add close step").assertIsNotEnabled()
        state = state.copy(saving = true, knock = knock.copy(closeSteps = steps.take(1)))
        compose.waitForIdle()
        compose.onNodeWithTag(ServerFormTags.KNOCK_SWITCH).assertIsNotEnabled()
        compose.onNodeWithTag(ServerFormTags.knockPort(open = true, index = 0)).assertIsNotEnabled()
        compose.onNodeWithContentDescription("Open step 1: TCP").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Remove close step 1").assertIsNotEnabled()
        compose.onNodeWithText("Add close step").assertIsNotEnabled()
        compose.onNodeWithTag(ServerFormTags.KNOCK_STEP_DELAY).assertIsNotEnabled()
        compose.onNodeWithTag(ServerFormTags.KNOCK_POST_DELAY).assertIsNotEnabled()
    }

    @Test
    fun `the password fields are masked and never show the typed text`() {
        setForm(loadedState())

        compose.onNodeWithTag(ServerFormTags.PASSWORD_FIELD).performScrollTo().performTextInput(TYPED_PASSWORD_TEXT)
        compose.onNodeWithTag(ServerFormTags.OPENCODE_PASSWORD_FIELD).performScrollTo().performTextInput(TYPED_PASSWORD_TEXT)

        compose.onNodeWithTag(ServerFormTags.PASSWORD_FIELD).assert(isPassword)
        compose.onNodeWithTag(ServerFormTags.OPENCODE_PASSWORD_FIELD).assert(isPassword)
        // What is drawn and read out: a text node, or a text field's shown text. `InputText` is left out on
        // purpose: Compose keeps the untransformed value there for tests and autofill, never for display.
        compose.onAllNodes(showsText(TYPED_PASSWORD_TEXT), useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodes(showsText("•".repeat(TYPED_PASSWORD_TEXT.length)), useUnmergedTree = true)
            .assertCountEquals(2)
        assertEquals(
            listOf(
                ServerFormIntent.PasswordChanged(TYPED_PASSWORD_TEXT),
                ServerFormIntent.OpencodePasswordChanged(TYPED_PASSWORD_TEXT),
            ),
            intents,
        )
    }

    @Test
    fun `removing the saved opencode password also drops a typed replacement`() {
        setForm(loadedState(isNew = false).copy(storedOpencodePassword = true))

        compose.onNodeWithTag(ServerFormTags.OPENCODE_PASSWORD_FIELD).performScrollTo().performTextInput(TYPED_PASSWORD_TEXT)
        compose.onNodeWithTag(ServerFormTags.CLEAR_OPENCODE_PASSWORD_BUTTON).performScrollTo().performClick()

        compose.onAllNodes(showsText("•"), useUnmergedTree = true).assertCountEquals(0)
        assertEquals(
            listOf(
                ServerFormIntent.OpencodePasswordChanged(TYPED_PASSWORD_TEXT),
                ServerFormIntent.OpencodePasswordChanged(""),
                ServerFormIntent.ClearOpencodePassword,
            ),
            intents,
        )
    }

    @Test
    fun `the password fields empty when the presenter no longer holds a typed password`() {
        var state by mutableStateOf(loadedState())
        compose.setForm({ state }) { intents += it }
        compose.onNodeWithTag(ServerFormTags.PASSWORD_FIELD).performScrollTo().performTextInput(TYPED_PASSWORD_TEXT)
        compose.onNodeWithTag(ServerFormTags.OPENCODE_PASSWORD_FIELD).performScrollTo().performTextInput(TYPED_PASSWORD_TEXT)
        state = state.copy(passwordEntered = true, opencodePasswordEntered = true)
        compose.waitForIdle()
        compose.onAllNodes(showsText("•".repeat(TYPED_PASSWORD_TEXT.length)), useUnmergedTree = true)
            .assertCountEquals(2)

        // As after a successful save: the presenter dropped what was typed.
        state = state.copy(passwordEntered = false, opencodePasswordEntered = false)
        compose.waitForIdle()

        compose.onAllNodes(showsText("•"), useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun `the auth switch sends the chosen method`() {
        var state by mutableStateOf(loadedState())
        compose.setForm({ state }) { intents += it }

        compose.onNodeWithTag(ServerFormTags.AUTH_PASSWORD_OPTION).assertIsSelected()
        // The auth rows sit at the bottom edge of Robolectric's 320x470dp screen, and how far down depends on
        // the SDK's window insets. A tap lands at the node's on-screen center, so a row below the fold gets no
        // tap at all: scroll each one into view first.
        compose.onNodeWithTag(ServerFormTags.AUTH_KEY_OPTION).performScrollTo().performClick()
        assertEquals(listOf<ServerFormIntent>(ServerFormIntent.AuthMethodChanged(ServerFormAuthMethod.Key)), intents)

        state = state.copy(authMethod = ServerFormAuthMethod.Key)
        compose.waitForIdle()
        compose.onNodeWithTag(ServerFormTags.AUTH_KEY_OPTION).assertIsSelected()
        compose.onAllNodesWithTag(ServerFormTags.PASSWORD_FIELD).assertCountEquals(0)

        compose.onNodeWithTag(ServerFormTags.AUTH_PASSWORD_OPTION).performScrollTo().performClick()
        assertEquals(ServerFormIntent.AuthMethodChanged(ServerFormAuthMethod.Password), intents.last())
    }

    @Test
    fun `key login lists the keys and sends the picked one`() {
        setForm(
            loadedState().copy(
                authMethod = ServerFormAuthMethod.Key,
                keys = listOf(HOME_KEY, WORK_KEY),
                selectedKey = HOME_KEY.id,
            ),
        )

        compose.onNodeWithTag(ServerFormTags.key(HOME_KEY.id)).performScrollTo().assertIsSelected()
        compose.onNodeWithTag(ServerFormTags.key(WORK_KEY.id)).performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag(ServerFormTags.MANAGE_KEYS).performScrollTo().performClick()

        assertEquals(listOf(ServerFormIntent.KeySelected(WORK_KEY.id), ServerFormIntent.ManageKeys), intents)
    }

    @Test
    fun `save, cancel, back and removing the opencode password send their intents`() {
        setForm(loadedState(isNew = false).copy(storedOpencodePassword = true))

        compose.onNodeWithTag(ServerFormTags.CLEAR_OPENCODE_PASSWORD_BUTTON).performScrollTo().performClick()
        compose.onNodeWithTag(ServerFormTags.SAVE).performScrollTo().performClick()
        compose.onNodeWithTag(ServerFormTags.CANCEL).performScrollTo().performClick()
        compose.onNodeWithContentDescription("Go back").performClick()

        assertEquals(
            listOf(
                ServerFormIntent.ClearOpencodePassword,
                ServerFormIntent.Save,
                ServerFormIntent.Cancel,
                ServerFormIntent.Cancel,
            ),
            intents,
        )
    }

    @Test
    fun `the keyboard action of the last field saves`() {
        setForm(loadedState())

        compose.onNodeWithTag(ServerFormTags.OPENCODE_PASSWORD_FIELD).performScrollTo().performImeAction()

        assertEquals(listOf<ServerFormIntent>(ServerFormIntent.Save), intents)
    }

    @Test
    fun `dismissing a form error sends its intent`() {
        setForm(loadedState().copy(error = ServerFormError.SaveFailed))

        compose.onNodeWithContentDescription("Dismiss error").performClick()

        assertEquals(listOf<ServerFormIntent>(ServerFormIntent.DismissError), intents)
    }

    @Test
    fun `while loading the form is not shown`() {
        setForm(ServerFormState(isNew = false))

        compose.onNodeWithContentDescription("Loading server…").assertIsDisplayed()
        compose.onAllNodesWithTag(ServerFormTags.NAME).assertCountEquals(0)
        compose.onAllNodesWithTag(ServerFormTags.SAVE).assertCountEquals(0)
    }

    @Test
    fun `while saving nothing can be changed or sent again`() {
        setForm(loadedState().copy(saving = true, storedOpencodePassword = true))

        listOf(
            ServerFormTags.NAME,
            ServerFormTags.HOST,
            ServerFormTags.PORT,
            ServerFormTags.USERNAME,
            ServerFormTags.AUTH_PASSWORD_OPTION,
            ServerFormTags.AUTH_KEY_OPTION,
            ServerFormTags.PASSWORD_FIELD,
            ServerFormTags.OPENCODE_PASSWORD_FIELD,
            ServerFormTags.CLEAR_OPENCODE_PASSWORD_BUTTON,
            ServerFormTags.SAVE,
        ).forEach { compose.onNodeWithTag(it).performScrollTo().assertIsNotEnabled() }
        compose.onNodeWithTag(ServerFormTags.CANCEL).performScrollTo().assertIsEnabled()
        compose.onNodeWithTag(ServerFormTags.SAVE).performClick()
        assertTrue(intents.isEmpty(), "a disabled save sends nothing: $intents")
    }

    @Test
    fun `every tap target is at least 48dp`() {
        var state by mutableStateOf(loadedState(isNew = false).copy(storedOpencodePassword = true))
        compose.setForm({ state })

        listOf(
            ServerFormTags.AUTH_PASSWORD_OPTION,
            ServerFormTags.AUTH_KEY_OPTION,
            ServerFormTags.CLEAR_OPENCODE_PASSWORD_BUTTON,
            ServerFormTags.SAVE,
            ServerFormTags.CANCEL,
        ).forEach { compose.onNodeWithTag(it).performScrollTo().assertTouchSizeIsAtLeast(48.dp) }

        state = state.copy(authMethod = ServerFormAuthMethod.Key, keys = listOf(WORK_KEY))
        compose.waitForIdle()
        listOf(ServerFormTags.key(WORK_KEY.id), ServerFormTags.MANAGE_KEYS)
            .forEach { compose.onNodeWithTag(it).performScrollTo().assertTouchSizeIsAtLeast(48.dp) }
    }
}
