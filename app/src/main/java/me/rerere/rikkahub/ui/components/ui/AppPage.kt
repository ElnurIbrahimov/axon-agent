package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.theme.appSurfaces

object AppPageDefaults {
    /** The page margin AppPage adds to the content padding, left and right. */
    val HorizontalPadding = 16.dp

    /** How strongly the frosted bar blurs what scrolls under it. */
    val FrostBlur = 24.dp

    /** How much paper lies over the blur: enough that the title always reads. */
    const val FrostPaperAlpha = 0.72f
}

/**
 * The one page frame: a large serif title on the paper that collapses to a compact bar as the
 * content scrolls, a back arrow, optional actions, and the insets handled once. Content scrolls
 * under a frosted paper bar (the content blurred, with paper laid over it); where the phone
 * cannot blur, or before anything sits under it, the bar is plain paper. The padding handed to
 * [content] already holds the top bar, the system bars, the keyboard and the 16dp page margin,
 * unless a [bottomBar] is given; the bottomBar then handles the navigation bar and keyboard
 * itself. [compact] pins a one-row bar for content that never scrolls it away (a WebView, a
 * terminal, an editor).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppPage(
    title: String,
    modifier: Modifier = Modifier,
    navigationIcon: @Composable () -> Unit = { BackButton() },
    actions: @Composable RowScope.() -> Unit = {},
    snackbarHost: @Composable () -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    compact: Boolean = false,
    content: @Composable (PaddingValues) -> Unit,
) {
    val scrollBehavior = if (compact) {
        TopAppBarDefaults.pinnedScrollBehavior()
    } else {
        TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    }
    val colors = MaterialTheme.colorScheme
    // The bar draws no fill of its own: the frost below is its fill.
    val barColors = TopAppBarDefaults.topAppBarColors(
        containerColor = Color.Transparent,
        scrolledContainerColor = Color.Transparent,
        navigationIconContentColor = colors.onSurface,
        titleContentColor = colors.onSurface,
        actionIconContentColor = colors.onSurfaceVariant,
    )
    val hazeState = rememberHazeState()
    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            val barModifier = Modifier.frostedBar(hazeState, scrollBehavior)
            if (compact) {
                TopAppBar(
                    title = {
                        Text(text = title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    navigationIcon = navigationIcon,
                    actions = actions,
                    scrollBehavior = scrollBehavior,
                    colors = barColors,
                    modifier = barModifier,
                )
            } else {
                LargeTopAppBar(
                    title = { Text(text = title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = navigationIcon,
                    actions = actions,
                    // Shorter than the stock 152dp: the title starts closer to the content.
                    expandedHeight = 120.dp,
                    scrollBehavior = scrollBehavior,
                    colors = barColors,
                    modifier = barModifier,
                )
            }
        },
        snackbarHost = snackbarHost,
        floatingActionButton = floatingActionButton,
        bottomBar = bottomBar,
        containerColor = colors.background,
        contentColor = colors.onSurface,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        val padding = remember(innerPadding) { PageMarginPadding(innerPadding) }
        // Marks the padding's insets as used, so a page that still calls imePadding() or
        // navigationBarsPadding() itself gets no second gap. The content is the frost's source.
        Box(Modifier.fillMaxSize().hazeSource(hazeState).consumeWindowInsets(padding)) { content(padding) }
    }
}

/**
 * The bar's frosted paper. Blurs only once content sits under the bar (the flag flips once per
 * scroll-under, recomposing the bar alone, never the page); before that, and where blur is not
 * available, the bar is a plain paper fill: the page colour at rest, half-way to the card
 * colour while content sits under it. A hairline marks the bar's edge over content; both are
 * read in the draw phase.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Modifier.frostedBar(hazeState: HazeState, scrollBehavior: TopAppBarScrollBehavior): Modifier {
    val paper = MaterialTheme.colorScheme.background
    val card = MaterialTheme.appSurfaces.card
    val hairline = MaterialTheme.appSurfaces.cardBorder
    val under by remember(scrollBehavior) { derivedStateOf { scrollBehavior.state.overlappedFraction > 0.01f } }
    val style = remember(paper, card, under) {
        val plain = if (under) lerp(paper, card, 0.5f) else paper
        HazeBlurStyle {
            blurEnabled(under)
            blurRadius(AppPageDefaults.FrostBlur)
            backgroundColor(paper)
            colorEffects(listOf(HazeColorEffect.tint(plain.copy(alpha = AppPageDefaults.FrostPaperAlpha))))
            fallbackColorEffect(HazeColorEffect.tint(plain))
        }
    }
    return this
        .hazeBlur(input = HazeInput.Sources(hazeState), style = style)
        .drawWithContent {
            drawContent()
            if (scrollBehavior.state.overlappedFraction > 0.01f) {
                drawLine(hairline, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1f)
            }
        }
}

/**
 * The Scaffold's padding plus the page margin, read only when asked. The Scaffold's padding is
 * state updated during measure, so reading it at layout time keeps the bar collapse and the
 * keyboard animation from recomposing the page body every frame.
 */
private class PageMarginPadding(private val inner: PaddingValues) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection) =
        inner.calculateLeftPadding(layoutDirection) + AppPageDefaults.HorizontalPadding

    override fun calculateTopPadding() = inner.calculateTopPadding()

    override fun calculateRightPadding(layoutDirection: LayoutDirection) =
        inner.calculateRightPadding(layoutDirection) + AppPageDefaults.HorizontalPadding

    override fun calculateBottomPadding() = inner.calculateBottomPadding()
}
