// Copyright (c) 2026 Jeff DeWall
// SPDX-License-Identifier: GPL-3.0-or-later

package com.walknsqualk.wnsreader

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import kotlin.math.abs
import kotlin.math.roundToInt

/** Light or dark screens: following Android's dark theme, or set in the app. */
enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    LIGHT("Light"),
    DARK("Dark"),
}

/**
 * The greys the screens use beside MaterialTheme's two colours: secondary
 * text, placeholders, light rules and the shading behind looked-up and
 * half-known words. Read through [LocalInk] so they follow the theme.
 *
 * Manga pages and what's drawn on them (bubble outlines, the card
 * picture's crop shade) don't change with the theme: they sit on the
 * page's own picture.
 */
data class Ink(
    val paper: Color,
    val text: Color,
    /** Secondary text: page numbers, paths, "Asking…". */
    val dim: Color,
    /** Placeholders and the ebook's page-turn arrows. */
    val faint: Color,
    /** Light rules between list rows. */
    val rule: Color,
    /** Behind the looked-up span. */
    val shade: Color,
    /** Behind study mode's words that have needed help. */
    val tint: Color,
)

val LightInk = Ink(
    paper = Color.White,
    text = Color.Black,
    dim = Color.DarkGray,
    faint = Color.Gray,
    rule = Color.LightGray,
    shade = Color(0xFFD8D8D8),
    tint = Color(0xFFEDEDED),
)

/**
 * White on black rather than Material's soft greys: on the Daylight's
 * display contrast is what reads, in the dark as much as in daylight.
 */
val DarkInk = Ink(
    paper = Color.Black,
    text = Color.White,
    dim = Color(0xFFB4B4B4),
    faint = Color(0xFF8A8A8A),
    rule = Color(0xFF4A4A4A),
    shade = Color(0xFF555555),
    tint = Color(0xFF303030),
)

/**
 * Warm paper and brown ink for ebook pages, for less contrast than black
 * on white. On the Daylight's monochrome display it reads as a soft grey
 * page with dark grey text.
 */
val SepiaInk = Ink(
    paper = Color(0xFFF4ECD8),
    text = Color(0xFF5B4636),
    dim = Color(0xFF7A6650),
    faint = Color(0xFF9C8B75),
    rule = Color(0xFFD9CBB0),
    shade = Color(0xFFE0CFAE),
    tint = Color(0xFFEBE0C6),
)

/** An ebook page's colours: the app's theme, or always sepia. */
enum class EbookPage(val label: String) {
    THEME("Follow theme"),
    SEPIA("Sepia"),
}

/** The ink an ebook page is drawn in, given the setting and the theme. */
fun ebookPageInk(page: EbookPage, dark: Boolean): Ink = when (page) {
    EbookPage.SEPIA -> SepiaInk
    EbookPage.THEME -> if (dark) DarkInk else LightInk
}

/**
 * [content] on [ink]'s paper, with [ink] as its theme: the ebook page and
 * its bars, which can be sepia while the rest of the app isn't.
 */
@Composable
fun PagePaper(ink: Ink, modifier: Modifier, content: @Composable () -> Unit) {
    WnsTheme(dark = ink == DarkInk, ink = ink) {
        Surface(modifier = modifier, color = ink.paper, contentColor = ink.text) { content() }
    }
}

val LocalInk = staticCompositionLocalOf { LightInk }

val LocalAppearance = staticCompositionLocalOf<Appearance> { error("No Appearance provided") }

/**
 * The theme and the screen light, as state the whole app reads. Both are
 * saved in [Prefs] as they change.
 *
 * **Screen light** is the window's own brightness, not the system's: it
 * needs no permission, applies only while wns-reader is in front, and
 * goes back to the system's level when it isn't. Null follows the system.
 */
class Appearance(private val prefs: Prefs) {
    var mode by mutableStateOf(prefs.themeMode)
        private set

    var brightness by mutableStateOf(prefs.screenBrightness)
        private set

    /** Bumped on every volume-key step, so the level indicator shows again. */
    var brightnessNudges by mutableIntStateOf(0)
        private set

    /**
     * Set while a reader is open ([VolumeKeysSetBrightness]): the volume
     * keys step [brightness] instead of changing the volume.
     */
    var volumeKeysSetBrightness = false

    fun changeMode(value: ThemeMode) {
        mode = value
        prefs.themeMode = value
    }

    fun changeBrightness(value: Float?) {
        brightness = value
        prefs.screenBrightness = value
    }

    /**
     * One step up ([direction] 1) or down (-1) the [BRIGHTNESS_STEPS],
     * from the app's level, or from the system's while it follows the
     * system.
     */
    fun stepBrightness(direction: Int, context: Context) {
        val from = brightness ?: systemBrightness(context)
        val nearest = BRIGHTNESS_STEPS.indices.minBy { abs(BRIGHTNESS_STEPS[it] - from) }
        val next = (nearest + direction).coerceIn(0, BRIGHTNESS_STEPS.lastIndex)
        changeBrightness(BRIGHTNESS_STEPS[next])
        brightnessNudges++
    }

    @Composable
    fun isDark(): Boolean = when (mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
}

/**
 * The volume keys' steps, closer together at the dim end where the eye
 * tells them apart. 0 turns the Daylight's backlight off, leaving the
 * display reflective.
 */
private val BRIGHTNESS_STEPS = listOf(0f, 0.01f, 0.03f, 0.06f, 0.1f, 0.15f, 0.22f, 0.3f, 0.4f, 0.5f, 0.62f, 0.75f, 0.87f, 1f)

/** The system's brightness setting as 0..1; reading it needs no permission. */
private fun systemBrightness(context: Context): Float =
    runCatching { Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f }
        .getOrDefault(0.5f)
        .coerceIn(0f, 1f)

/** How a level reads in the indicator and on the settings screen. */
fun brightnessLabel(value: Float?): String = when (value) {
    null -> "System"
    0f -> "Backlight off"
    else -> "${(value * 100).roundToInt()}%"
}

/**
 * While this is in the composition the volume keys step the screen light
 * (MainActivity.dispatchKeyEvent). The readers call it; everywhere else
 * the keys change the volume as usual.
 */
@Composable
fun VolumeKeysSetBrightness() {
    val appearance = LocalAppearance.current
    DisposableEffect(appearance) {
        appearance.volumeKeysSetBrightness = true
        onDispose { appearance.volumeKeysSetBrightness = false }
    }
}

/**
 * The readers' bar button that flips between light and dark. It sets the
 * app's own choice, so after it the theme no longer follows the system
 * (Settings › Reading puts that back).
 */
@Composable
fun ThemeToggleButton() {
    val appearance = LocalAppearance.current
    val dark = appearance.isDark()
    TextButton(onClick = { appearance.changeMode(if (dark) ThemeMode.LIGHT else ThemeMode.DARK) }) {
        ButtonLabel(if (dark) "Light" else "Dark")
    }
}

/**
 * Black and white with no tinted surfaces, either way round: the
 * Daylight's reflective display has no colour worth relying on, and
 * contrast is what reads.
 */
@Composable
fun WnsTheme(dark: Boolean, ink: Ink = if (dark) DarkInk else LightInk, content: @Composable () -> Unit) {
    val scheme = if (dark) {
        darkColorScheme(
            primary = ink.text,
            onPrimary = ink.paper,
            secondary = ink.text,
            onSecondary = ink.paper,
            background = ink.paper,
            onBackground = ink.text,
            surface = ink.paper,
            onSurface = ink.text,
            surfaceVariant = ink.paper,
            onSurfaceVariant = ink.text,
            surfaceContainer = ink.paper,
            surfaceContainerHigh = ink.paper,
            surfaceContainerHighest = ink.paper,
            outline = ink.text,
        )
    } else {
        lightColorScheme(
            primary = ink.text,
            onPrimary = ink.paper,
            secondary = ink.text,
            onSecondary = ink.paper,
            background = ink.paper,
            onBackground = ink.text,
            surface = ink.paper,
            onSurface = ink.text,
            surfaceVariant = ink.paper,
            onSurfaceVariant = ink.text,
            surfaceContainer = ink.paper,
            surfaceContainerHigh = ink.paper,
            surfaceContainerHighest = ink.paper,
            outline = ink.text,
        )
    }
    CompositionLocalProvider(LocalInk provides ink) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
