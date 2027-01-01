package io.github.thewisekd.phopencode.feature.chat.ui.composer

import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import io.github.thewisekd.phopencode.core.navigation.PendingImage
import io.github.thewisekd.phopencode.core.ui.theme.PhopencodeTheme
import io.github.thewisekd.phopencode.feature.chat.logic.contract.AttachmentError
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatFailure
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerAction
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerError
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerIntent
import io.github.thewisekd.phopencode.feature.chat.logic.contract.SendFailure
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

/**
 * The texts of the composer in one language. [fieldHint] is the empty field's placeholder; [send]
 * and [stop] name the round icon button for a screen reader. Specific send errors lead with the reason;
 * other errors say what failed ([failed]) followed by why ([reasons]).
 */
internal data class ExpectedComposerStrings(
    val attach: String,
    val showImages: String,
    val fourImages: String,
    val removeSecond: String,
    val rejected: String,
    val full: String,
    val reattach: String,
    val sendReasons: Map<SendFailure, String>,
    val smallerImages: String,
    val unavailable: String,
    val fieldHint: String,
    val send: String,
    val stop: String,
    val sending: String,
    val stopping: String,
    val steer: String,
    val queue: String,
    val failed: Map<ComposerAction, String>,
    val reasons: Map<ChatFailure, String>,
)

/** What the composer shows, the same in each language; a subclass sets the language and its texts. */
abstract class ComposerLanguageContract {
    @get:Rule
    val compose = createComposeRule()

    internal abstract val strings: ExpectedComposerStrings

    private fun shows(text: String) = compose.onNodeWithText(text).performScrollTo().assertIsDisplayed()

    private fun named(name: String) = compose.onNodeWithContentDescription(name).performScrollTo().assertIsDisplayed()

    @Test
    fun `image actions have accessible names and full touch targets, and an image permits Send`() {
        val images = List(4) { PendingImage(byteArrayOf(1), "image/png", "private.png") }
        val harness = compose.setComposer(ready())
        named(strings.attach).assertTouchSizeIsAtLeast(48.dp).performClick()
        harness.state.value = running().copy(images = images)
        named(strings.attach).assertIsNotEnabled()
        named(strings.send).assertIsEnabled()
        named(strings.removeSecond).assertTouchSizeIsAtLeast(48.dp).performClick()
        assertEquals(listOf(ComposerIntent.PickImage, ComposerIntent.RemoveImage(images[1])), harness.intents)
        harness.state.value = ready().copy(images = images.take(2), sending = true)
        named(strings.attach).assertIsNotEnabled()
        named(strings.removeSecond).assertIsNotEnabled()
    }

    @Test
    fun `at the image limit TalkBack can reveal and remove attachments but not add another`() {
        val images = List(4) { PendingImage(byteArrayOf(1), "image/png", "private.png") }
        val state = ready("line\n".repeat(40)).copy(images = images)
        val intents = mutableListOf<ComposerIntent>()
        compose.setContent {
            PhopencodeTheme { Composer(state, { intents += it }, Modifier.height(96.dp)) }
        }
        val reveal = compose.onNodeWithContentDescription(strings.showImages).assertIsDisplayed().assertIsEnabled()
        assertEquals(strings.fourImages, reveal.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        reveal.performClick()
        compose.onNodeWithContentDescription(strings.attach).assertIsNotEnabled()
        compose.onNodeWithContentDescription(strings.removeSecond).assertIsDisplayed().performClick()
        assertEquals(listOf<ComposerIntent>(ComposerIntent.RemoveImage(images[1])), intents)
    }

    @Test
    fun `image errors explain a rejection and a full draft`() {
        val harness = compose.setComposer(ready().copy(attachmentError = AttachmentError.Image))
        shows(strings.rejected)
        harness.state.value = ready().copy(attachmentError = AttachmentError.Limit)
        shows(strings.full)
    }

    @Test
    fun `send diagnostics only include the reattachment reminder when images were discarded`() {
        val harness = compose.setComposer(ready())
        for ((failure, reason) in strings.sendReasons) {
            val error = ComposerError(ComposerAction.Send, ChatFailure.Unknown, failure)
            harness.state.value = ready(DRAFT).copy(error = error)
            shows(reason)
            compose.onNodeWithText(strings.reattach, substring = true).assertDoesNotExist()

            harness.state.value = ready().copy(error = error.copy(imagesRemoved = true))
            val advice = if (failure == SendFailure.Http(413)) " ${strings.smallerImages}" else ""
            shows("$reason$advice ${strings.reattach}")
        }
        val rejected = ComposerError(ComposerAction.Send, ChatFailure.Rejected, imagesRemoved = true)
        harness.state.value = ready().copy(error = rejected.copy(sendFailure = SendFailure.ImageUnavailable))
        shows("${strings.unavailable} ${strings.reattach}")
        harness.state.value = ready(DRAFT).copy(error = rejected)
        shows("${strings.reasons.getValue(ChatFailure.Rejected)} ${strings.reattach}")
    }

    @Test
    fun `an idle composer shows its field with the hint, and Send`() {
        compose.setComposer(ready())

        shows(strings.fieldHint)
        named(strings.send)
        compose.onNodeWithContentDescription(strings.stop).assertDoesNotExist()
        compose.onNodeWithText(strings.steer).assertDoesNotExist()
    }

    @Test
    fun `running work offers Stop and the delivery choice`() {
        compose.setComposer(running())

        named(strings.stop)
        shows(strings.steer)
        shows(strings.queue)
        compose.onNodeWithContentDescription(strings.send).assertDoesNotExist()
    }

    @Test
    fun `sending says so`() {
        compose.setComposer(ready(DRAFT).copy(sending = true))

        compose.onNodeWithContentDescription(strings.sending).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `stopping says so`() {
        compose.setComposer(running().copy(stopping = true))

        compose.onNodeWithContentDescription(strings.stopping).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `every failed action says which one and why`() {
        assertEquals(ComposerAction.entries.toSet(), strings.failed.keys)
        assertEquals(strings.failed.size, strings.failed.values.toSet().size, "messages must differ")
        assertEquals(ChatFailure.entries.toSet(), strings.reasons.keys)
        assertEquals(strings.reasons.size, strings.reasons.values.toSet().size, "messages must differ")
        val harness = compose.setComposer(ready())

        for ((action, failed) in strings.failed) {
            for ((failure, reason) in strings.reasons) {
                harness.state.value = ready().copy(error = ComposerError(action, failure))

                shows("$failed $reason")
            }
        }
    }
}
