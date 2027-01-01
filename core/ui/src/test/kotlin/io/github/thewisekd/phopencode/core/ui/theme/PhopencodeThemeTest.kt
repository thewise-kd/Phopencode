package io.github.thewisekd.phopencode.core.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.DrawStyle
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.thewisekd.phopencode.core.ui.component.PhopencodeScaffold
import io.github.thewisekd.phopencode.core.ui.component.textColor
import io.github.thewisekd.phopencode.core.ui.icon.PhopencodeIcons
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val SCREEN_TAG = "theme-test-screen"
private const val SCREEN_TEXT = "Sample"

/** Replay Material 3's drawBehind on the title's ancestor, without requiring native screenshots on arm64. */
private fun topBarBackground(title: LayoutInfo): Color {
    val bar = generateSequence(title.parentInfo) { it.parentInfo }
        .flatMap { it.getModifierInfo() }
        .mapNotNull { it.modifier as? ModifierNodeElement<*> }
        .first { it.nameFallback == "drawBehind" }
    val draw = bar.create() as DrawModifierNode
    var background = Color.Unspecified
    val scope = object : ContentDrawScope, DrawScope by CanvasDrawScope() {
        override fun drawContent() = Unit

        override fun drawRect(
            color: Color,
            topLeft: Offset,
            size: Size,
            alpha: Float,
            style: DrawStyle,
            colorFilter: ColorFilter?,
            blendMode: BlendMode,
        ) {
            background = color.copy(alpha = color.alpha * alpha)
        }
    }
    with(draw) { scope.draw() }
    return background
}

/** The levels of `MainActivityTest`: level 36 has no arm64 Linux runtime, so the Pi passes 26 only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 36])
class PhopencodeThemeTest {
    @get:Rule
    val compose = createComposeRule()

    private var scheme: ColorScheme? = null

    @Composable
    private fun CaptureScheme() {
        scheme = MaterialTheme.colorScheme
    }

    private fun assertScheme(expected: ColorScheme) {
        compose.runOnIdle { assertSame(expected, assertNotNull(scheme)) }
    }

    private fun assertScreenOpens(darkTheme: Boolean, expected: ColorScheme, status: PhopencodeStatusColors) {
        var content: Color? = null
        var warning: StatusColor? = null
        compose.setContent {
            PhopencodeTheme(darkTheme = darkTheme) {
                Surface(modifier = Modifier.fillMaxSize().testTag(SCREEN_TAG), color = MaterialTheme.colorScheme.background) {
                    content = LocalContentColor.current
                    warning = PhopencodeTheme.status.warning
                    Column(modifier = Modifier.padding(PhopencodeTheme.spacing.lg)) {
                        Text(text = SCREEN_TEXT, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }

        compose.onNodeWithTag(SCREEN_TAG).assertIsDisplayed()
        compose.onNodeWithText(SCREEN_TEXT).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(expected.onBackground, content)
            assertEquals(status.warning, warning)
        }
    }

    @Test
    fun `a screen opens in the light theme`() {
        assertScreenOpens(darkTheme = false, LightColorScheme, LightStatusColors)
    }

    @Test
    fun `a screen opens in the dark theme`() {
        assertScreenOpens(darkTheme = true, DarkColorScheme, DarkStatusColors)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun `the default follows a light system setting`() {
        compose.setContent { PhopencodeTheme { CaptureScheme() } }
        assertScheme(LightColorScheme)
    }

    @Test
    @Config(qualifiers = "night")
    fun `the default follows a dark system setting`() {
        compose.setContent { PhopencodeTheme { CaptureScheme() } }
        assertScheme(DarkColorScheme)
    }

    @Test
    @Config(qualifiers = "night")
    fun `an explicit light theme overrides a dark system setting`() {
        compose.setContent { PhopencodeTheme(darkTheme = false) { CaptureScheme() } }
        assertScheme(LightColorScheme)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun `an explicit dark theme overrides a light system setting`() {
        compose.setContent { PhopencodeTheme(darkTheme = true) { CaptureScheme() } }
        assertScheme(DarkColorScheme)
    }

    @Test
    fun `changing the theme setting recolors a running screen`() {
        var dark by mutableStateOf(false)
        var status: PhopencodeStatusColors? = null
        compose.setContent {
            PhopencodeTheme(darkTheme = dark) {
                CaptureScheme()
                status = PhopencodeTheme.status
            }
        }
        assertScheme(LightColorScheme)
        compose.runOnIdle { assertSame(LightStatusColors, status) }

        dark = true

        assertScheme(DarkColorScheme)
        compose.runOnIdle { assertSame(DarkStatusColors, status) }
    }

    @Test
    fun `an icon button on the bare activity background stays visible across theme changes`() {
        var dark by mutableStateOf(true)
        var tint = Color.Unspecified
        compose.setContent {
            PhopencodeTheme(darkTheme = dark) {
                // Like MainActivity, paint the background without a Surface supplying its own content color.
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    IconButton(onClick = {}) {
                        tint = LocalContentColor.current
                        Icon(PhopencodeIcons.Folder, contentDescription = "Files")
                    }
                }
            }
        }

        fun checkIcon(colors: ColorScheme) {
            compose.onNodeWithContentDescription("Files").assertIsDisplayed()
            compose.runOnIdle {
                val ratio = contrast(tint, colors.background)
                assertTrue(ratio >= 4.5, "Files contrast is $ratio:1 on the activity background")
                assertEquals(colors.onBackground, tint)
            }
        }
        checkIcon(DarkColorScheme)
        dark = false
        checkIcon(LightColorScheme)
        dark = true
        checkIcon(DarkColorScheme)
    }

    @Test
    fun `top bar actions and title stay legible when the theme changes`() {
        var dark by mutableStateOf(false)
        var tint = Color.Unspecified
        compose.setContent {
            PhopencodeTheme(darkTheme = dark) {
                PhopencodeScaffold(
                    title = SCREEN_TEXT,
                    onBack = {},
                    actions = {
                        IconButton(onClick = {}) {
                            tint = LocalContentColor.current
                            Icon(PhopencodeIcons.Git, contentDescription = "Git")
                        }
                    },
                ) {}
            }
        }

        fun checkBar(colors: ColorScheme) {
            compose.onNodeWithContentDescription("Git").assertIsDisplayed()
            val titleNode = compose.onNodeWithText(SCREEN_TEXT, useUnmergedTree = true)
            val title = titleNode.textColor()
            val layout = titleNode.fetchSemanticsNode().layoutInfo
            compose.runOnIdle {
                val background = topBarBackground(layout)
                assertEquals(colors.surfaceContainerLow, background)
                assertEquals(colors.onSurfaceVariant, tint)
                assertEquals(colors.onSurface, title)
                assertTrue(contrast(tint, background) >= 4.5)
                assertTrue(contrast(title, background) >= 4.5)
            }
        }
        checkBar(LightColorScheme)
        dark = true
        checkBar(DarkColorScheme)
    }

    @Test
    fun `top bar toggles distinguish checked from unchecked in both themes`() {
        var dark by mutableStateOf(false)
        var checked by mutableStateOf(false)
        var tint = Color.Unspecified
        compose.setContent {
            PhopencodeTheme(darkTheme = dark) {
                PhopencodeScaffold(
                    title = SCREEN_TEXT,
                    actions = {
                        IconToggleButton(checked = checked, onCheckedChange = { checked = it }) {
                            tint = LocalContentColor.current
                            Icon(PhopencodeIcons.Folder, contentDescription = "Toggle")
                        }
                    },
                ) {}
            }
        }
        val toggle = compose.onNodeWithContentDescription("Toggle")
        for (scheme in listOf(LightColorScheme, DarkColorScheme)) {
            dark = scheme === DarkColorScheme
            toggle.assertIsDisplayed().assertIsOff()
            val unchecked = compose.runOnIdle { tint }
            toggle.performClick().assertIsOn()
            compose.runOnIdle {
                assertTrue(unchecked != tint, "Both toggle states use $tint")
                assertEquals(scheme.primary, tint)
                assertTrue(contrast(unchecked, scheme.surfaceContainerLow) >= 4.5)
            }
            toggle.performClick()
        }
    }

    @Test
    fun `the theme provides the typography and code tokens`() {
        var typography: Typography? = null
        var code: CodeTypography? = null
        compose.setContent {
            PhopencodeTheme {
                typography = MaterialTheme.typography
                code = PhopencodeTheme.codeTypography
            }
        }
        compose.runOnIdle {
            assertSame(PhopencodeTypography, typography)
            assertSame(PhopencodeCodeTypography, code)
        }
    }

    @Test
    fun `the theme passes its shapes to Material in both schemes`() {
        var dark by mutableStateOf(false)
        var shapes: Shapes? = null
        compose.setContent {
            PhopencodeTheme(darkTheme = dark) {
                CaptureScheme()
                shapes = MaterialTheme.shapes
            }
        }
        assertScheme(LightColorScheme)
        compose.runOnIdle { assertSame(PhopencodeShapes, shapes) }

        dark = true

        assertScheme(DarkColorScheme)
        compose.runOnIdle { assertSame(PhopencodeShapes, shapes) }
    }

    @Test
    fun `spacing is readable from a composable nested below the theme`() {
        var spacing: PhopencodeSpacing? = null
        compose.setContent {
            PhopencodeTheme {
                Surface {
                    Column { spacing = PhopencodeTheme.spacing }
                }
            }
        }
        compose.runOnIdle { assertEquals(PhopencodeSpacing(), spacing) }
    }

    @Test
    fun `status colors outside the theme fail instead of showing the wrong scheme`() {
        assertFailsWith<IllegalStateException> {
            compose.setContent { PhopencodeTheme.status }
        }
    }
}
