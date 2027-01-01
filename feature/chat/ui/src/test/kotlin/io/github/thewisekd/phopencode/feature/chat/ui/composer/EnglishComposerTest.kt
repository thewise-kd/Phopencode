package io.github.thewisekd.phopencode.feature.chat.ui.composer

import io.github.thewisekd.phopencode.feature.chat.logic.contract.ChatFailure
import io.github.thewisekd.phopencode.feature.chat.logic.contract.ComposerAction
import io.github.thewisekd.phopencode.feature.chat.logic.contract.SendFailure
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Level 36 has no arm64 Linux runtime, so the Pi runs 26 only; CI runs both. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en")
class EnglishComposerTest : ComposerLanguageContract() {
    override val strings = ExpectedComposerStrings(
        attach = "Attach image",
        showImages = "Show attached images",
        fourImages = "Attached images: 4",
        removeSecond = "Remove image 2",
        rejected = "Could not attach this image. Choose a smaller PNG, JPEG or WebP image.",
        full = "You can attach up to 4 images per message.",
        reattach = "Reattach the images before retrying.",
        smallerImages = "Use smaller images.",
        unavailable = "The attached image is no longer available.",
        sendReasons = mapOf(
            SendFailure.Http(502) to "Server returned HTTP 502.",
            SendFailure.Http(413) to "Message too large (HTTP 413).",
            SendFailure.Http(429) to "Server returned HTTP 429.",
            SendFailure.Network to "Network error. Check chat history to avoid sending twice.",
            SendFailure.Timeout to "The request timed out. Check chat history to avoid sending twice.",
            SendFailure.MalformedResponse to "Unreadable server reply. Check chat history to avoid sending twice.",
            SendFailure.VersionTooOld to "The server version is too old.",
        ),
        fieldHint = "Message… / for commands, @ for files",
        send = "Send",
        stop = "Stop",
        sending = "Sending the message…",
        stopping = "Stopping the work…",
        steer = "Steer now",
        queue = "Queue",
        failed = mapOf(
            ComposerAction.Send to "The message could not be sent.",
            ComposerAction.Stop to "The work could not be stopped.",
        ),
        reasons = mapOf(
            ChatFailure.NotConnected to "There is no connection to the server. Go back and connect again.",
            ChatFailure.Unreachable to "The server could not be reached. Check the connection and try again.",
            ChatFailure.Unauthorized to "The server refused the credentials.",
            ChatFailure.NotFound to "The session no longer exists; it may have been deleted on another device.",
            ChatFailure.Conflict to "The session is busy or was changed meanwhile.",
            ChatFailure.Rejected to "The server refused the request.",
            ChatFailure.ServerFailed to "The server ran into an error.",
            ChatFailure.Unknown to "An unexpected error occurred.",
        ),
    )
}
