package io.github.thewisekd.phopencode.feature.files.ui.tree

import android.text.format.Formatter
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import io.github.thewisekd.phopencode.core.model.FileEntry
import io.github.thewisekd.phopencode.core.model.FileEntryType
import io.github.thewisekd.phopencode.core.navigation.FilesRoute
import io.github.thewisekd.phopencode.feature.files.logic.contract.FilesFailure
import io.github.thewisekd.phopencode.feature.files.logic.contract.TreeEntry
import io.github.thewisekd.phopencode.feature.files.logic.contract.TreeIntent
import io.github.thewisekd.phopencode.feature.files.logic.contract.TreeSort
import io.github.thewisekd.phopencode.feature.files.logic.contract.TreeState
import io.github.thewisekd.phopencode.feature.files.ui.setThemedAt
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

private val en = ENGLISH_TREE_STRINGS

/** Which intents the tree's controls send, and what each state enables. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36], qualifiers = "en")
class TreeScreenBehaviorTest {
    @get:Rule
    val compose = createComposeRule()

    private val intents = mutableListOf<TreeIntent>()

    private fun show(state: TreeState) = compose.setTreeScreen(state) { intents += it }

    private fun segment(name: String) =
        compose.onNode(hasText(name) and hasTestTag(TreeTags.PATH_SEGMENT) and hasAnyAncestor(hasTestTag(TreeTags.PATH_BAR)))

    @Test
    fun `the root keeps the placeholder tag`() {
        show(listing)

        compose.onNodeWithTag("placeholder:${FilesRoute.Tree(ROOT)}").assertExists()
    }

    @Test
    fun `tapping a folder or a file opens it`() {
        show(listing)

        compose.scrollTreeTo(hasText(docsFolder.entry.name))
        compose.onNodeWithText(docsFolder.entry.name).performClick()
        compose.scrollTreeTo(hasText(readme.entry.name))
        compose.onNodeWithText(readme.entry.name).performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.Open(docsFolder), TreeIntent.Open(readme)), intents)
    }

    @Test
    fun `a long press shows the entry's actions`() {
        show(listing)

        compose.scrollTreeTo(hasText(readme.entry.name))
        compose.onNodeWithText(readme.entry.name).performTouchInput { longClick() }

        assertEquals(listOf<TreeIntent>(TreeIntent.ShowActions(readme)), intents)
    }

    @Test
    fun `a row's action button shows the entry's actions`() {
        show(listing)

        compose.scrollTreeTo(hasContentDescription(en.actionsFor(link.entry.name)))
        compose.onNodeWithContentDescription(en.actionsFor(link.entry.name)).performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.ShowActions(link)), intents)
    }

    @Test
    fun `up at the project and parent roots explicitly browses the next parent`() {
        val state = mutableStateOf(listing)
        compose.setContent { TreeContent(state.value) { intents += it } }

        compose.onNodeWithContentDescription(en.up).assertIsEnabled().performClick()
        compose.runOnIdle { state.value = parentListing }
        segment("work").assertIsNotEnabled()
        segment(ROOT_NAME).assertDoesNotExist()
        compose.onNodeWithContentDescription(en.up).assertIsEnabled().performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.BrowseParent, TreeIntent.BrowseParent), intents)
    }

    @Test
    fun `up is disabled at the filesystem root but the session folder is still reachable`() {
        show(TreeState(directory = ROOT, browseRoot = "/", folder = "/"))

        compose.onNodeWithContentDescription(en.up).assertIsNotEnabled()
        compose.onNodeWithText(en.returnToProject).performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.ReturnToProject), intents)
    }

    @Test
    fun `outside the project the path starts at the browse root and up stays within it`() {
        show(parentListing.copy(folder = sibling.entry.path, entries = emptyList()))

        segment("other").assertIsNotEnabled()
        segment("work").performScrollTo().performClick()
        compose.onNodeWithContentDescription(en.up).assertIsEnabled().performClick()
        compose.onNodeWithText(en.returnToProject).performClick()

        assertEquals(listOf(TreeIntent.OpenFolder(PARENT), TreeIntent.Up, TreeIntent.ReturnToProject), intents)
    }

    @Test
    fun `up is enabled below the project's folder and sends Up`() {
        show(listing.copy(folder = MAIN))

        compose.onNodeWithContentDescription(en.up).assertIsEnabled().performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.Up), intents)
    }

    @Test
    fun `the path bar opens the folders above the one shown`() {
        show(listing.copy(folder = MAIN))

        segment(ROOT_NAME).performScrollTo().performClick()
        segment("src").performScrollTo().performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.OpenFolder(ROOT), TreeIntent.OpenFolder(SRC)), intents)
    }

    @Test
    fun `the folder shown is not a button`() {
        show(listing.copy(folder = MAIN))

        segment("main").performScrollTo().assertIsNotEnabled().performClick()

        assertEquals(emptyList(), intents)
    }

    @Test
    fun `system back goes up a folder below the project's folder`() {
        var dispatcher: OnBackPressedDispatcher? = null
        compose.setContent {
            dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            TreeContent(listing.copy(folder = SRC)) { intents += it }
        }

        compose.runOnIdle { dispatcher!!.onBackPressed() }

        assertEquals(listOf<TreeIntent>(TreeIntent.Up), intents)
    }

    @Test
    fun `system back is left to the app at the project's folder`() {
        var dispatcher: OnBackPressedDispatcher? = null
        compose.setContent {
            dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            TreeContent(listing) { intents += it }
        }

        compose.runOnIdle { assertEquals(false, dispatcher!!.hasEnabledCallbacks()) }
        assertEquals(emptyList(), intents)
    }

    @Test
    fun `system back outside the project goes up then returns to the session at the browse root`() {
        val state = mutableStateOf(parentListing.copy(folder = sibling.entry.path, entries = emptyList()))
        var dispatcher: OnBackPressedDispatcher? = null
        compose.setContent {
            dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            TreeContent(state.value) { intents += it }
        }

        compose.runOnIdle {
            dispatcher!!.onBackPressed()
            state.value = parentListing
        }
        compose.runOnIdle {
            dispatcher!!.onBackPressed()
            state.value = listing
        }
        compose.runOnIdle { assertEquals(false, dispatcher!!.hasEnabledCallbacks()) }

        assertEquals(listOf<TreeIntent>(TreeIntent.Up, TreeIntent.ReturnToProject), intents)
    }

    @Test
    fun `outside the project rows open without action buttons or long press and top back closes`() {
        show(parentListing)

        for (row in parentListing.entries) {
            compose.scrollTreeTo(hasText(row.entry.name))
            compose.onNodeWithContentDescription(en.actionsFor(row.entry.name)).assertDoesNotExist()
            compose.onNodeWithText(row.entry.name)
                .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
                .performClick()
        }
        compose.onNodeWithContentDescription("Go back").performClick()

        assertEquals(listOf(TreeIntent.Open(sibling), TreeIntent.Open(parentFile), TreeIntent.Close), intents)
    }

    @Test
    fun `a parent file can be reached and opened in a short window with large text`() {
        compose.setThemedAt {
            TreeScreen(route, parentListing, { intents += it }, Modifier.requiredHeight(154.dp))
        }

        compose.onNodeWithTag(TreeTags.LIST).performScrollToKey(parentFile.entry.path)
        compose.onNodeWithText(parentFile.entry.name).assertIsDisplayed().performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.Open(parentFile)), intents)
    }

    @Test
    fun `resizing at the top keeps the wrapped external header visible`() {
        val height = mutableStateOf(214.dp)
        compose.setThemedAt(fontScale = 1f) {
            ResizableParent(180.dp, height.value)
        }

        val scrollingNotice = hasText(en.returnToProject) and hasAnyAncestor(hasTestTag(TreeTags.LIST))
        compose.onNode(scrollingNotice).assertIsDisplayed()
        compose.runOnIdle { height.value += 2.dp }
        compose.onNode(scrollingNotice).assertIsDisplayed()
        compose.onNodeWithContentDescription(en.up).assertIsDisplayed()
    }

    @Test
    fun `widening a deeply scrolled tree pins the shorter notice and keeps the same file visible`() {
        val width = mutableStateOf(180.dp)
        compose.setThemedAt(fontScale = 1f) {
            ResizableParent(width.value, 214.dp)
        }

        val middle = longParent.entries[50].entry
        compose.onNodeWithTag(TreeTags.LIST).performScrollToKey(middle.path)
        compose.onNodeWithText(middle.name).assertIsDisplayed()
        compose.onNodeWithText(en.returnToProject).assertIsNotDisplayed()

        compose.runOnIdle { width.value = 360.dp }
        compose.onNodeWithText(en.returnToProject).assertIsDisplayed()
        compose.onNodeWithContentDescription(en.up).assertIsDisplayed()
        compose.onNodeWithText(middle.name).assertIsDisplayed()
    }

    @Test
    fun `outside the project options allow hidden files sort and refresh without new folder`() {
        show(parentListing)

        compose.onNodeWithContentDescription(en.more).performClick()
        compose.onNodeWithTag(TreeTags.NEW_FOLDER).assertDoesNotExist()
        compose.onNodeWithTag(TreeTags.SHOW_HIDDEN).performScrollTo().performClick()
        compose.onNodeWithTag(TreeTags.SORT_SIZE).performScrollTo().performClick()
        compose.onNodeWithTag(TreeTags.REFRESH).performScrollTo().performClick()

        assertEquals(
            listOf(TreeIntent.SetShowHidden(true), TreeIntent.SortBy(TreeSort.Size), TreeIntent.Refresh),
            intents,
        )
    }

    @Test
    fun `the top bar's back closes the tree`() {
        show(listing.copy(folder = SRC))

        compose.onNodeWithContentDescription("Go back").performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.Close), intents)
    }

    @Test
    fun `search and transfers send their intents`() {
        show(listing)

        compose.onNodeWithContentDescription(en.search).performClick()
        compose.onNodeWithContentDescription(en.transfers).performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.OpenSearch, TreeIntent.OpenTransfer), intents)
    }

    @Test
    fun `new folder sends NewFolder and closes the options`() {
        show(listing)

        compose.onNodeWithContentDescription(en.more).performClick()
        compose.onNodeWithTag(TreeTags.NEW_FOLDER).performScrollTo().performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.NewFolder), intents)
        compose.onNodeWithTag(TreeTags.OPTIONS).assertDoesNotExist()
    }

    @Test
    fun `refresh sends Refresh and closes the options`() {
        show(listing)

        compose.onNodeWithContentDescription(en.more).performClick()
        compose.onNodeWithTag(TreeTags.REFRESH).performScrollTo().performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.Refresh), intents)
        compose.onNodeWithTag(TreeTags.OPTIONS).assertDoesNotExist()
    }

    @Test
    fun `refresh is disabled while a folder loads`() {
        show(listing.copy(refreshing = true))

        compose.onNodeWithContentDescription(en.more).performClick()

        compose.onNodeWithTag(TreeTags.REFRESH).performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun `the hidden files switch shows the state and sends its opposite`() {
        show(listing)

        compose.onNodeWithContentDescription(en.more).performClick()
        compose.onNodeWithTag(TreeTags.SHOW_HIDDEN).performScrollTo().assertIsOff().performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.SetShowHidden(true)), intents)
    }

    @Test
    fun `hidden files shown can be hidden again`() {
        show(listing.copy(showHidden = true))

        compose.onNodeWithContentDescription(en.more).performClick()
        compose.onNodeWithTag(TreeTags.SHOW_HIDDEN).performScrollTo().assertIsOn().performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.SetShowHidden(false)), intents)
    }

    @Test
    fun `the sort in use is selected and another one is sent`() {
        show(listing.copy(sort = TreeSort.Modified))

        compose.onNodeWithContentDescription(en.more).performClick()
        compose.onNodeWithTag(TreeTags.SORT_NAME).performScrollTo().assertIsNotSelected()
        compose.onNodeWithTag(TreeTags.SORT_MODIFIED).performScrollTo().assertIsSelected()
        compose.onNodeWithTag(TreeTags.SORT_SIZE).performScrollTo().assertIsNotSelected().performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.SortBy(TreeSort.Size)), intents)
    }

    @Test
    fun `close shuts the options without an intent`() {
        show(listing)

        compose.onNodeWithContentDescription(en.more).performClick()
        compose.onNodeWithTag(TreeTags.OPTIONS_CLOSE).performScrollTo().performClick()

        compose.onNodeWithTag(TreeTags.OPTIONS).assertDoesNotExist()
        assertEquals(emptyList(), intents)
    }

    @Test
    fun `show hidden on an empty folder sends SetShowHidden`() {
        show(TreeState(directory = ROOT, loading = false))

        compose.onNodeWithText(en.showHiddenAction).performScrollTo().performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.SetShowHidden(true)), intents)
    }

    @Test
    fun `retry sends Retry`() {
        show(TreeState(directory = ROOT, loading = false, error = FilesFailure.Unreachable))

        // The banner sits above the list, out of any scroller, so it stays in view.
        compose.onNodeWithText(en.retry).performClick()

        assertEquals(listOf<TreeIntent>(TreeIntent.Retry), intents)
    }

    @Test
    fun `an error keeps the rows still shown`() {
        show(listing.copy(error = FilesFailure.Unreachable))

        compose.onNodeWithTag(TreeTags.ERROR).assertExists()
        compose.scrollTreeTo(hasText(readme.entry.name))
        compose.onNodeWithText(readme.entry.name).assertIsDisplayed()
    }

    @Test
    fun `a first load shows no empty message`() {
        show(TreeState(directory = ROOT))

        compose.onNodeWithTag(TreeTags.LOADING).assertExists()
        compose.onNodeWithText(en.emptyTitle).assertDoesNotExist()
    }

    @Test
    fun `a file's size is shown in the phone's format`() {
        var size = ""
        compose.setContent {
            size = Formatter.formatShortFileSize(LocalContext.current, 2048)
            TreeContent(listing) { intents += it }
        }

        compose.onNodeWithText(size, useUnmergedTree = true).assertExists()
    }
}

private val longParent = parentListing.copy(
    entries = List(100) { TreeEntry(FileEntry(path = "$PARENT/file-$it", type = FileEntryType.File)) },
)

@Composable
private fun ResizableParent(width: Dp, height: Dp) {
    // Legacy Robolectric doesn't wrap like a phone. Give the narrow header taller button rows.
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides if (width < 240.dp) 64.dp else 48.dp) {
        TreeScreen(route, longParent, {}, Modifier.requiredSize(width, height))
    }
}
