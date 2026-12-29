package io.github.thewisekd.phopencode.feature.connect.ui.serverform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.thewisekd.phopencode.feature.connect.logic.contract.KnockForm
import io.github.thewisekd.phopencode.feature.connect.logic.contract.KnockStepInput
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerFormAuthMethod
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerFormError
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerFormField
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerFormFieldError
import io.github.thewisekd.phopencode.feature.connect.logic.contract.ServerFormState
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

/** The texts of `strings_connect_serverform.xml`, as a user of that language reads them. */
data class ExpectedServerFormStrings(
    val titleNew: String,
    val titleEdit: String,
    val name: String,
    val host: String,
    val port: String,
    val username: String,
    val authPasswordLabel: String,
    val authKeyLabel: String,
    val passwordLabel: String,
    val passwordKeepHint: String,
    val opencodePasswordLabel: String,
    val opencodePasswordClearLabel: String,
    val opencodePortLabel: String,
    val opencodePortHelp: String,
    val knockTitle: String,
    val knockError: String,
    val knockRepair: String,
    val knockEditor: List<String>,
    val keysEmpty: String,
    val manageKeys: String,
    val loading: String,
    val save: String,
    val saving: String,
    val cancel: String,
    val fieldErrors: Map<Pair<ServerFormField, ServerFormFieldError>, String>,
    val formErrors: Map<ServerFormError, String>,
)

/**
 * The screen's texts, once per language: a subclass fixes the language with a qualifier. Every field
 * error and every form error the contract defines must have its own message.
 */
abstract class ServerFormLanguageContract {
    @get:Rule
    val compose = createComposeRule()

    protected abstract val strings: ExpectedServerFormStrings

    @Test
    fun `every field error has a message`() {
        val all = ServerFormField.entries.flatMap { field -> ServerFormFieldError.entries.map { field to it } }
        assertEquals(all.toSet(), strings.fieldErrors.keys, "the expected strings cover every field error")
        var state by mutableStateOf(loadedState())
        compose.setForm({ state })

        all.forEach { (field, error) ->
            val method = if (field == ServerFormField.Key) ServerFormAuthMethod.Key else ServerFormAuthMethod.Password
            state = loadedState().copy(
                authMethod = method,
                keys = listOf(WORK_KEY),
                fieldErrors = mapOf(field to error),
            )
            compose.waitForIdle()
            compose.onNodeWithText(strings.fieldErrors.getValue(field to error), useUnmergedTree = true)
                .performScrollTo()
                .assertIsDisplayed()
        }
    }

    @Test
    fun `every form error has a message`() {
        assertEquals(ServerFormError.entries.toSet(), strings.formErrors.keys)
        var state by mutableStateOf(loadedState())
        compose.setForm({ state })

        ServerFormError.entries.forEach { error ->
            state = loadedState().copy(error = error)
            compose.waitForIdle()
            compose.onNodeWithText(strings.formErrors.getValue(error), useUnmergedTree = true).assertIsDisplayed()
        }
    }

    @Test
    fun `a new server form names its fields and actions`() {
        compose.setForm({ loadedState().copy(storedPassword = true) })

        // In the top bar, outside the scrolling form.
        compose.onNodeWithText(strings.titleNew, useUnmergedTree = true).assertIsDisplayed()
        listOf(
            strings.name,
            strings.host,
            strings.port,
            strings.username,
            strings.authPasswordLabel,
            strings.authKeyLabel,
            strings.passwordLabel,
            strings.passwordKeepHint,
            strings.opencodePasswordLabel,
            strings.opencodePortLabel,
            strings.opencodePortHelp,
            strings.save,
            strings.cancel,
        ).forEach { compose.onNodeWithText(it, useUnmergedTree = true).performScrollTo().assertIsDisplayed() }
    }

    @Test
    fun `an unavailable sequence explains both recovery options even when collapsed`() {
        var state by mutableStateOf(
            loadedState(isNew = false).copy(knock = KnockForm(enabled = true), knockNeedsRepair = true),
        )
        compose.setForm({ state })
        compose.onNodeWithTag(ServerFormTags.KNOCK_SWITCH).assertDoesNotExist()
        compose.onNodeWithText(strings.knockRepair).performScrollTo().assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, strings.knockRepair))

        state = state.copy(knockInvalid = true)
        compose.waitForIdle()
        compose.onNodeWithText(strings.knockRepair).assertIsDisplayed()
        compose.onNodeWithText(strings.knockTitle).performScrollTo().performClick()
        compose.onNodeWithTag(ServerFormTags.KNOCK_SWITCH).assertIsOn().assertIsEnabled()
        compose.onNodeWithTag(ServerFormTags.knockPort(open = true, index = 0)).assertIsEnabled()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
    }

    @Test
    fun `an invalid knock is announced even when collapsed and explains the limits when expanded`() {
        val knock = KnockForm(
            enabled = true,
            openSteps = listOf(KnockStepInput("65536")),
            closeSteps = listOf(KnockStepInput("1")),
            stepDelayMillis = "2001",
            postKnockDelayMillis = "-1",
        )
        var state by mutableStateOf(loadedState().copy(knock = knock))
        compose.setForm({ state })
        compose.onNodeWithText(strings.knockTitle).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag(ServerFormTags.KNOCK_SWITCH).assertDoesNotExist()
        compose.onNodeWithTag(ServerFormTags.SAVE).performScrollTo().performClick()
        state = state.copy(knockInvalid = true)
        compose.waitForIdle()

        compose.onNodeWithText(strings.knockError).assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, strings.knockError))
        compose.onNodeWithTag(ServerFormTags.KNOCK_SWITCH).assertDoesNotExist()
        compose.onNodeWithText(strings.knockTitle).performScrollTo().performClick()
        strings.knockEditor.forEach {
            compose.onNodeWithText(it, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun `knock fields mark whitespace and overlong numbers even when the numeric value fits`() {
        val knock = KnockForm(
            enabled = true,
            openSteps = listOf(KnockStepInput(" 1")),
            closeSteps = listOf(KnockStepInput("000001")),
            stepDelayMillis = "00150",
            postKnockDelayMillis = "400 ",
        )
        compose.setForm({ loadedState().copy(knock = knock, knockInvalid = true) })
        compose.onNodeWithText(strings.knockTitle).performScrollTo().performClick()
        listOf(
            ServerFormTags.knockPort(open = true, index = 0),
            ServerFormTags.knockPort(open = false, index = 0),
            ServerFormTags.KNOCK_STEP_DELAY,
            ServerFormTags.KNOCK_POST_DELAY,
        ).forEach { tag ->
            compose.onNodeWithTag(tag).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
        }
    }

    @Test
    fun `an invalid opencode port shows its error in place of the help`() {
        compose.setForm({
            loadedState().copy(
                opencodePort = "0",
                fieldErrors = mapOf(ServerFormField.OpencodePort to ServerFormFieldError.Invalid),
            )
        })

        compose.onNodeWithText(
            strings.fieldErrors.getValue(ServerFormField.OpencodePort to ServerFormFieldError.Invalid),
            useUnmergedTree = true,
        ).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(strings.opencodePortHelp, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `an edited server with a saved opencode password offers to remove it`() {
        compose.setForm({ loadedState(isNew = false).copy(storedOpencodePassword = true) })

        compose.onNodeWithText(strings.titleEdit, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(strings.opencodePasswordClearLabel, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `key login without keys says so and offers key management`() {
        compose.setForm({ loadedState().copy(authMethod = ServerFormAuthMethod.Key) })

        compose.onNodeWithText(strings.keysEmpty, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(strings.manageKeys, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `loading and saving are named`() {
        var state by mutableStateOf(ServerFormState(isNew = false))
        compose.setForm({ state })
        compose.onNodeWithContentDescription(strings.loading).assertIsDisplayed()

        state = loadedState().copy(saving = true)
        compose.waitForIdle()
        compose.onNodeWithText(strings.saving, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
    }
}
