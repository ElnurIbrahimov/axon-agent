package me.rerere.rikkahub.ui.theme

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.R

@OptIn(ExperimentalTextApi::class)
private fun interAt(weight: FontWeight) = Font(
    resId = R.font.inter_variable,
    weight = weight,
    variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)),
)

/** Inter (SIL OFL, licence in assets/licenses) - the app's sans face. */
val Inter = FontFamily(
    interAt(FontWeight.Normal),
    interAt(FontWeight.Medium),
    interAt(FontWeight.SemiBold),
    interAt(FontWeight.Bold),
)

@OptIn(ExperimentalTextApi::class)
private fun serifAt(weight: FontWeight) = Font(
    resId = R.font.source_serif4_variable,
    weight = weight,
    variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)),
)

@OptIn(ExperimentalTextApi::class)
private fun serifTextAt(weight: FontWeight) = Font(
    resId = R.font.source_serif4_variable,
    weight = weight,
    variationSettings = FontVariation.Settings(
        FontVariation.weight(weight.weight),
        // The optical-size axis set for reading sizes: sturdier strokes and wider spacing than
        // the display cut the titles use.
        FontVariation.opticalSizing(16.sp),
    ),
)

/** Source Serif 4 cut for reading at body sizes: replies use it. */
val SourceSerifText = FontFamily(
    serifTextAt(FontWeight.Normal),
    serifTextAt(FontWeight.Medium),
    serifTextAt(FontWeight.SemiBold),
    serifTextAt(FontWeight.Bold),
)

/** Source Serif 4 (SIL OFL, licence in assets/licenses) - page titles, the greeting, dialog titles. */
val SourceSerif = FontFamily(
    serifAt(FontWeight.Normal),
    serifAt(FontWeight.Medium),
    serifAt(FontWeight.SemiBold),
    serifAt(FontWeight.Bold),
)

private val base = Typography()

// Sizes and line heights stay Material's. Roboto's tracking is tuned for short labels;
// Inter wants it tighter, and titles read better semibold.
private fun TextStyle.inter(tracking: Float, weight: FontWeight? = null) =
    copy(fontFamily = Inter, letterSpacing = tracking.sp, fontWeight = weight ?: fontWeight)

// The serif is drawn for reading at size: no negative tracking, and a medium weight carries a
// title without shouting.
private fun TextStyle.serif(weight: FontWeight? = null) =
    copy(fontFamily = SourceSerif, letterSpacing = 0.sp, fontWeight = weight ?: fontWeight)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
val Typography = Typography(
    displayLarge = base.displayLarge.serif(FontWeight.Normal),
    displayMedium = base.displayMedium.serif(FontWeight.Normal),
    displaySmall = base.displaySmall.serif(FontWeight.Normal),
    headlineLarge = base.headlineLarge.serif(FontWeight.Medium),
    headlineMedium = base.headlineMedium.serif(FontWeight.Medium),
    headlineSmall = base.headlineSmall.serif(FontWeight.Medium),
    titleLarge = base.titleLarge.serif(FontWeight.Medium),
    titleMedium = base.titleMedium.inter(-0.1f, FontWeight.SemiBold),
    titleSmall = base.titleSmall.inter(0f, FontWeight.Medium),
    bodyLarge = base.bodyLarge.inter(-0.1f, FontWeight.Normal),
    bodyMedium = base.bodyMedium.inter(0f, FontWeight.Normal),
    bodySmall = base.bodySmall.inter(0.1f, FontWeight.Normal),
    labelLarge = base.labelLarge.inter(0f, FontWeight.Medium),
    labelMedium = base.labelMedium.inter(0.1f, FontWeight.Medium),
    labelSmall = base.labelSmall.inter(0.2f, FontWeight.Medium),
    // Emphasized styles keep Material's heavier weights.
    displayLargeEmphasized = base.displayLargeEmphasized.serif(),
    displayMediumEmphasized = base.displayMediumEmphasized.serif(),
    displaySmallEmphasized = base.displaySmallEmphasized.serif(),
    headlineLargeEmphasized = base.headlineLargeEmphasized.serif(),
    headlineMediumEmphasized = base.headlineMediumEmphasized.serif(),
    headlineSmallEmphasized = base.headlineSmallEmphasized.serif(),
    titleLargeEmphasized = base.titleLargeEmphasized.serif(),
    titleMediumEmphasized = base.titleMediumEmphasized.inter(-0.1f),
    titleSmallEmphasized = base.titleSmallEmphasized.inter(0f),
    bodyLargeEmphasized = base.bodyLargeEmphasized.inter(-0.1f),
    bodyMediumEmphasized = base.bodyMediumEmphasized.inter(0f),
    bodySmallEmphasized = base.bodySmallEmphasized.inter(0.1f),
    labelLargeEmphasized = base.labelLargeEmphasized.inter(0f),
    labelMediumEmphasized = base.labelMediumEmphasized.inter(0.1f),
    labelSmallEmphasized = base.labelSmallEmphasized.inter(0.2f),
)

// Named roles for content, as opposed to chrome. Pages pick a role, not a size: the thing itself
// (a memory, an idea, a person) reads in the serif and larger; supporting lines are sans at 16;
// bodySmall is left for metadata.

/** The day's greeting on Today ("Good evening, Sam"): the serif at display size. */
val Typography.greeting: TextStyle
    get() = displaySmall.copy(fontSize = 32.sp, lineHeight = 40.sp, fontWeight = FontWeight.Normal)

/** A memory, an idea, a person's name, a short empty-state line: the serif's reading cut at 20. */
val Typography.contentTitle: TextStyle
    get() = titleLarge.copy(
        fontFamily = SourceSerifText,
        fontSize = 20.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )

/** Longer content text in a list row (a memory in the list, an idea's body): serif at 17. */
val Typography.contentBody: TextStyle
    get() = bodyLarge.copy(
        fontFamily = SourceSerifText,
        fontSize = 17.sp,
        lineHeight = 25.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )

/** The line under a content title: sans at 16, the size Claude's app runs body at. */
val Typography.contentLine: TextStyle
    get() = bodyLarge

@OptIn(ExperimentalTextApi::class)
val JetbrainsMono = FontFamily(
    Font(
        resId = R.font.jetbrains_mono,
        variationSettings = FontVariation.Settings(
            FontVariation.weight(FontWeight.Normal.weight),
        )
    )
)
