package io.github.thewisekd.phopencode.core.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

// Tonal palettes: the number is the tone, 0 is black and 100 is white. Screens read
// roles from `MaterialTheme.colorScheme`, never these. Every role is set below, since
// a role left out silently keeps Material's purple baseline value.
//
// The interface uses neon pink on dark surfaces and a deeper pink on light surfaces
// for readable text. Muted rose and violet support it, with pink-tinted neutrals.

private val Pink10 = Color(0xFF350020)
private val Pink20 = Color(0xFF510032)
private val Pink30 = Color(0xFF65003F)
private val Pink40 = Color(0xFFB00069)
private val NeonPink = Color(0xFFFF60BD)
private val Pink90 = Color(0xFFFFD7EC)

// Muted rose for secondary controls and tonal buttons.
private val Rose10 = Color(0xFF2B1420)
private val Rose20 = Color(0xFF422936)
private val Rose30 = Color(0xFF5B3D4C)
private val Rose40 = Color(0xFF754E62)
private val Rose80 = Color(0xFFE9B9D0)
private val Rose90 = Color(0xFFFBD8EA)

// Violet accent.
private val Violet10 = Color(0xFF250D3F)
private val Violet20 = Color(0xFF3B1B5C)
private val Violet30 = Color(0xFF532E76)
private val Violet40 = Color(0xFF6A3895)
private val Violet80 = Color(0xFFDAB6FF)
private val Violet90 = Color(0xFFEFDCFF)

private val Red10 = Color(0xFF410002)
private val Red20 = Color(0xFF690005)
// A deep, muted red for the dark error container, so a dark error card does not glare.
private val Red25 = Color(0xFF6E1A16)
private val Red40 = Color(0xFFBA1A1A)
private val Red80 = Color(0xFFFFB4AB)
private val Red90 = Color(0xFFFFDAD6)

// Blush-tinted light neutrals.
private val Neutral10 = Color(0xFF261821)
private val Neutral20 = Color(0xFF36242E)
private val Neutral86 = Color(0xFFEBD6E2)
private val Neutral89 = Color(0xFFF0D8E6)
private val Neutral90 = Color(0xFFF3DFEB)
private val Neutral91 = Color(0xFFF6E1ED)
private val Neutral93 = Color(0xFFF9E7F1)
private val Neutral95 = Color(0xFFFCECF5)
private val Neutral96 = Color(0xFFFFF0F8)
private val Neutral98 = Color(0xFFFFF7FB)
private val Neutral100 = Color(0xFFFFFFFF)

// Deep plum neutrals give dark surfaces a pink tint without using flat black.
private val Ink4 = Color(0xFF140910)
private val Ink6 = Color(0xFF1A0D17)
private val Ink11 = Color(0xFF24131F)
private val Ink13 = Color(0xFF291823)
private val Ink16 = Color(0xFF301E2A)
private val Ink21 = Color(0xFF392632)
private val Ink24 = Color(0xFF412C3A)

private val NeutralVariant30 = Color(0xFF3F2A37)
private val NeutralVariant50 = Color(0xFF7D6574)
private val NeutralVariant60 = Color(0xFFAA899D)
private val NeutralVariant80 = Color(0xFFD8BDCE)
private val NeutralVariant82 = Color(0xFFDBC1D0)
private val NeutralVariant90 = Color(0xFFF1DAE8)

private val Scrim = Color(0xFF000000)

internal val LightColorScheme: ColorScheme = lightColorScheme(
    primary = Pink40,
    onPrimary = Neutral100,
    primaryContainer = Pink90,
    onPrimaryContainer = Pink10,
    inversePrimary = NeonPink,
    secondary = Rose40,
    onSecondary = Neutral100,
    secondaryContainer = Rose90,
    onSecondaryContainer = Rose10,
    tertiary = Violet40,
    onTertiary = Neutral100,
    tertiaryContainer = Violet90,
    onTertiaryContainer = Violet10,
    background = Neutral98,
    onBackground = Neutral10,
    surface = Neutral98,
    onSurface = Neutral10,
    surfaceVariant = NeutralVariant90,
    onSurfaceVariant = NeutralVariant30,
    surfaceTint = Pink40,
    inverseSurface = Neutral20,
    inverseOnSurface = Neutral95,
    error = Red40,
    onError = Neutral100,
    errorContainer = Red90,
    onErrorContainer = Red10,
    outline = NeutralVariant50,
    outlineVariant = NeutralVariant82,
    scrim = Scrim,
    surfaceBright = Neutral98,
    surfaceContainer = Neutral93,
    surfaceContainerHigh = Neutral91,
    surfaceContainerHighest = Neutral89,
    surfaceContainerLow = Neutral96,
    surfaceContainerLowest = Neutral100,
    surfaceDim = Neutral86,
    primaryFixed = Pink90,
    primaryFixedDim = NeonPink,
    onPrimaryFixed = Pink10,
    onPrimaryFixedVariant = Pink30,
    secondaryFixed = Rose90,
    secondaryFixedDim = Rose80,
    onSecondaryFixed = Rose10,
    onSecondaryFixedVariant = Rose30,
    tertiaryFixed = Violet90,
    tertiaryFixedDim = Violet80,
    onTertiaryFixed = Violet10,
    onTertiaryFixedVariant = Violet30,
)

internal val DarkColorScheme: ColorScheme = darkColorScheme(
    primary = NeonPink,
    onPrimary = Pink20,
    primaryContainer = Pink30,
    onPrimaryContainer = Pink90,
    inversePrimary = Pink40,
    secondary = Rose80,
    onSecondary = Rose20,
    secondaryContainer = Rose30,
    onSecondaryContainer = Rose90,
    tertiary = Violet80,
    onTertiary = Violet20,
    tertiaryContainer = Violet30,
    onTertiaryContainer = Violet90,
    background = Ink6,
    onBackground = Neutral90,
    surface = Ink6,
    onSurface = Neutral90,
    surfaceVariant = NeutralVariant30,
    onSurfaceVariant = NeutralVariant80,
    surfaceTint = NeonPink,
    inverseSurface = Neutral90,
    inverseOnSurface = Neutral20,
    error = Red80,
    onError = Red20,
    errorContainer = Red25,
    onErrorContainer = Red90,
    outline = NeutralVariant60,
    outlineVariant = NeutralVariant30,
    scrim = Scrim,
    surfaceBright = Ink24,
    surfaceContainer = Ink13,
    surfaceContainerHigh = Ink16,
    surfaceContainerHighest = Ink21,
    surfaceContainerLow = Ink11,
    surfaceContainerLowest = Ink4,
    surfaceDim = Ink6,
    primaryFixed = Pink90,
    primaryFixedDim = NeonPink,
    onPrimaryFixed = Pink10,
    onPrimaryFixedVariant = Pink30,
    secondaryFixed = Rose90,
    secondaryFixedDim = Rose80,
    onSecondaryFixed = Rose10,
    onSecondaryFixedVariant = Rose30,
    tertiaryFixed = Violet90,
    tertiaryFixedDim = Violet80,
    onTertiaryFixed = Violet10,
    onTertiaryFixedVariant = Violet30,
)
