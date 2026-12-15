package me.rerere.rikkahub.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.ui.theme.presets.CLAY_THEME_ID
import me.rerere.rikkahub.ui.theme.presets.livingPaper
import me.rerere.rikkahub.ui.hooks.rememberAmoledDarkMode
import me.rerere.rikkahub.ui.hooks.rememberCurrentColorMode
import me.rerere.rikkahub.ui.hooks.rememberUserSettingsState

private val ExtendLightColors = lightExtendColors()
private val ExtendDarkColors = darkExtendColors()
val LocalExtendColors = compositionLocalOf { ExtendLightColors }

val LocalDarkMode = compositionLocalOf { false }

private val AMOLED_DARK_BACKGROUND = Color(0xFF000000)

/**
 * Black mode, all the way through. Only `background` and `surface` used to turn black, so the
 * sidebar, sheets, composer and bubbles - all surface *containers* - stayed the scheme's
 * blue-grey. The whole surface ramp becomes neutral near-black (the lowest tiers pure
 * black, each step up just enough to separate a card from the page); accents are kept.
 */
internal fun ColorScheme.toAmoled(): ColorScheme = copy(
    background = AMOLED_DARK_BACKGROUND,
    surface = AMOLED_DARK_BACKGROUND,
    surfaceDim = AMOLED_DARK_BACKGROUND,
    surfaceContainerLowest = AMOLED_DARK_BACKGROUND,
    surfaceContainerLow = AMOLED_DARK_BACKGROUND,
    surfaceContainer = Color(0xFF0B0B0C),
    surfaceContainerHigh = Color(0xFF141416),
    surfaceContainerHighest = Color(0xFF1C1C1F),
    surfaceBright = Color(0xFF232326),
    surfaceVariant = Color(0xFF141416),
    outlineVariant = Color(0xFF2A2A2E),
)

@Serializable
enum class ColorMode {
    SYSTEM,
    LIGHT,
    DARK
}

/** Whether the app draws dark: its own colour mode, or the phone's when that mode is System. */
fun isAppDark(colorMode: ColorMode, systemDark: Boolean): Boolean = when (colorMode) {
    ColorMode.SYSTEM -> systemDark
    ColorMode.LIGHT -> false
    ColorMode.DARK -> true
}

/** The status and navigation bar icons take the app's dark state: light icons on a dark app. */
@Composable
internal fun SystemBarAppearance(darkTheme: Boolean) {
    val view = LocalView.current
    if (view.isInEditMode) return
    // enableEdgeToEdge re-applies its own bar look on every configuration change (a phone
    // dark-mode flip included); keying on the configuration puts the app's look back after it.
    val configuration = LocalConfiguration.current
    DisposableEffect(view, darkTheme, configuration) {
        val window = (view.context as Activity).window
        val controller = WindowCompat.getInsetsController(window, view)
        val previousLightStatusBars = controller.isAppearanceLightStatusBars
        val previousLightNavigationBars = controller.isAppearanceLightNavigationBars
        controller.apply {
            isAppearanceLightStatusBars = !darkTheme
            isAppearanceLightNavigationBars = !darkTheme
        }
        onDispose {
            // 嵌套主题（如终端的深色主题）退出时恢复原有系统栏图标颜色。
            controller.isAppearanceLightStatusBars = previousLightStatusBars
            controller.isAppearanceLightNavigationBars = previousLightNavigationBars
        }
    }
}

@Composable
fun AxonTheme(
    colorMode: ColorMode = rememberCurrentColorMode(),
    content: @Composable () -> Unit
) {
    val settings by rememberUserSettingsState()

    val darkTheme = isAppDark(colorMode, isSystemInDarkTheme())
    val amoledDarkMode by rememberAmoledDarkMode()

    val availability = themeAvailability(settings.dynamicColor, Build.VERSION.SDK_INT)

    // The resolved preset travels with its scheme so its hand-made surfaces can be provided;
    // it is null while wallpaper colours are on.
    val presetTheme: PresetTheme? = if (availability.active) {
        null
    } else {
        findThemeById(settings.themeId, settings.customThemes) ?: findPresetTheme(settings.themeId)
    }
    val colorScheme = when {
        // Keep the explicit SDK guard visible to lint as well as the shared policy: the
        // dynamic*ColorScheme APIs are API 31+ and minSdk is 26.
        availability.active && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        else -> (presetTheme ?: findPresetTheme(settings.themeId)).getColorScheme(dark = darkTheme)
    }
    // Living paper: Clay's sheet follows the time of day. Not in black mode (black is the
    // point) and not for other themes, whose paper is their own.
    val livingPaperOn = settings.displaySetting.livingPaper &&
        presetTheme?.id == CLAY_THEME_ID &&
        !(darkTheme && amoledDarkMode)
    val paperMinute = rememberPaperMinute(enabled = livingPaperOn)
    // A new scheme rebuilds the whole app (the colour scheme and the surfaces are static locals):
    // keyed on the paper colour itself, not the clock, so a step that changes nothing changes
    // nothing, and held while a reply streams (PaperHold).
    val paperLatch = remember { PaperLatch() }
    val paper = if (livingPaperOn) paperLatch.paper(livingPaper(paperMinute, darkTheme), holding = PaperHold.held) else null
    val colorSchemeConverted = remember(darkTheme, amoledDarkMode, colorScheme, paper) {
        when {
            darkTheme && amoledDarkMode -> colorScheme.toAmoled()
            paper != null -> colorScheme.withPaper(paper)
            else -> colorScheme
        }
    }
    val surfaces = remember(presetTheme, colorSchemeConverted, darkTheme, amoledDarkMode) {
        resolveAppSurfaces(presetTheme, colorSchemeConverted, darkTheme, amoledDarkMode)
    }
    val extendColors = if (darkTheme) ExtendDarkColors else ExtendLightColors

    SystemBarAppearance(darkTheme)

    val linkContext = LocalContext.current
    CompositionLocalProvider(
        LocalDarkMode provides darkTheme,
        LocalExtendColors provides extendColors,
        LocalAppSurfaces provides surfaces,
        // Links tapped in replies: a link no app can open shows a message instead of crashing.
        androidx.compose.ui.platform.LocalUriHandler provides
            androidx.compose.runtime.remember(linkContext) { me.rerere.rikkahub.ui.components.richtext.SafeUriHandler(linkContext) },
    ) {
        MaterialExpressiveTheme(
            colorScheme = colorSchemeConverted,
            typography = Typography,
            shapes = AppShapes,
            content = content,
            motionScheme = MotionScheme.expressive()
        )
    }
}

val MaterialTheme.extendColors
    @Composable
    @ReadOnlyComposable
    get() = LocalExtendColors.current

/** The scheme with [paper] as its page: the background and the surface that equals it. */
internal fun ColorScheme.withPaper(paper: Color): ColorScheme = copy(background = paper, surface = paper)

/**
 * What holds the living paper still: a chat whose reply is streaming on screen. Swapping the
 * paper rebuilds every visible paragraph and code block, a hitch mid-reply.
 */
internal object PaperHold {
    private val holders = androidx.compose.runtime.mutableStateSetOf<Any>()

    /** True while anything holds the paper. Snapshot state: the theme swaps once it is let go. */
    val held: Boolean get() = holders.isNotEmpty()

    fun hold(holder: Any) {
        holders += holder
    }

    fun release(holder: Any) {
        holders -= holder
    }
}

/**
 * The paper shown: the clock's colour, except while held, when the one already shown stays.
 * Read in composition; it only remembers what it last returned.
 */
internal class PaperLatch {
    private var shown: Color? = null

    fun paper(live: Color, holding: Boolean): Color {
        val current = shown
        if (current != null && holding) return current
        shown = live
        return live
    }
}

/** How often the living paper looks at the clock; it moves in [PAPER_STEP_MINUTES] steps. */
private const val PAPER_CHECK_MS = 60_000L
internal const val PAPER_STEP_MINUTES = 5

/** The minute of the day, rounded down to the paper's step, so the theme recomposes at most every few minutes. */
internal fun paperMinuteOf(hour: Int, minute: Int): Int = (hour * 60 + minute) / PAPER_STEP_MINUTES * PAPER_STEP_MINUTES

private fun paperMinuteNow(): Int = java.time.LocalTime.now().let { paperMinuteOf(it.hour, it.minute) }

/**
 * The paper's minute of the day while [enabled]. A check a minute that only changes the value
 * every [PAPER_STEP_MINUTES], so the whole theme recomposes a few times an hour, never per frame.
 */
@Composable
private fun rememberPaperMinute(enabled: Boolean): Int {
    val minute = produceState(initialValue = paperMinuteNow(), enabled) {
        if (!enabled) return@produceState
        while (true) {
            value = paperMinuteNow()
            delay(PAPER_CHECK_MS)
        }
    }
    return minute.value
}
