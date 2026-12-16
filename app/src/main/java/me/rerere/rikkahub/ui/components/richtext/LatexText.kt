package me.rerere.rikkahub.ui.components.richtext

import android.graphics.Rect
import android.util.Log
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.noties.jlatexmath.JLatexMathDrawable
import ru.noties.jlatexmath.JLatexMathSplitter

private const val TAG = "LatexText"

/** How long a formula typeset off the main thread takes to fade in. */
private const val LATEX_FADE_MS = 180

fun assumeLatexSize(latex: String, fontSize: Float): Rect {
    return runCatching {
        JLatexMathDrawable.builder(latex)
            .textSize(fontSize)
            .padding(0)
            .build()
            .bounds
    }.getOrElse { Rect(0, 0, 0, 0) }
}

/** Display formulas, typeset once each for the whole app (by formula, size and colours). */
internal val displayLatexCache = LatexCache<JLatexMathDrawable?>(maxEntries = 128) { key ->
    runCatching { JLatexMathDrawable.builder(processLatex(key.latex)).textSize(key.fontPx).color(key.color).background(key.background).padding(0).align(JLatexMathDrawable.ALIGN_LEFT).build() }
        .onFailure { Log.w(TAG, "latex typeset failed", it) }
        .getOrNull()
}

/** Inline formulas split at top-level operators so they wrap, typeset once each for the whole app. */
internal val inlineLatexCache = LatexCache<List<JLatexMathDrawable>>(maxEntries = 256) { key ->
    runCatching { JLatexMathSplitter.split(processLatex(key.latex), key.maxWidthPx, key.fontPx, key.color) }
        .onFailure { Log.w(TAG, "latex split failed", it) }
        .getOrElse { emptyList() }
}

/**
 * The sizes and colours the chat's formulas are typeset in, learnt from the formulas drawn in this
 * process (a reply's text size and colour). A reply got ready ahead (warmMarkdownParse) has its
 * formulas typeset in these too, so it shows typeset on its first frame. Only the last few are
 * kept: a chat's replies share one or two.
 */
internal object LatexStyles {
    private const val KEEP = 3
    private val inline = LinkedHashMap<Pair<Float, Int>, Unit>(4, 0.75f, true)
    private val display = LinkedHashMap<Triple<Float, Int, Int>, Unit>(4, 0.75f, true)

    @Synchronized
    fun sawInline(fontPx: Float, color: Int) {
        inline[fontPx to color] = Unit
        trim(inline)
    }

    @Synchronized
    fun sawDisplay(fontPx: Float, color: Int, background: Int) {
        display[Triple(fontPx, color, background)] = Unit
        trim(display)
    }

    @Synchronized
    fun inlineStyles(): List<Pair<Float, Int>> = inline.keys.toList()

    @Synchronized
    fun displayStyles(): List<Triple<Float, Int, Int>> = display.keys.toList()

    private fun <K> trim(map: LinkedHashMap<K, Unit>) {
        val eldest = map.keys.iterator()
        while (map.size > KEEP && eldest.hasNext()) {
            eldest.next()
            eldest.remove()
        }
    }
}

/**
 * Typesets [inline] and [display] formulas (as a reply's source gives them) into the formula
 * caches in every style in [LatexStyles], on the calling thread: call it off the main thread.
 */
internal fun warmFormulas(inline: List<String>, display: List<String>) {
    val distinctInline = inline.distinct()
    val distinctDisplay = display.distinct().map(::processLatex)
    warmInto(inlineLatexCache, newestStyleFirst(LatexStyles.inlineStyles(), distinctInline) { (fontPx, color), formula ->
        LatexKey(formula, fontPx, color, maxWidthPx = fontPx * 2)
    })
    warmInto(displayLatexCache, newestStyleFirst(LatexStyles.displayStyles(), distinctDisplay) { (fontPx, color, background), formula ->
        LatexKey(formula, fontPx, color, background)
    })
}

/**
 * The keys to warm: every formula in the style seen last first (the one on screen now), then the
 * older ones. [stylesOldestFirst] is LatexStyles' order; the budget used to go to the oldest style.
 */
internal fun <S> newestStyleFirst(stylesOldestFirst: List<S>, formulas: List<String>, key: (S, String) -> LatexKey): List<LatexKey> =
    stylesOldestFirst.asReversed().flatMap { style -> formulas.map { formula -> key(style, formula) } }

/**
 * Typesets [keys] into [cache], in order, but no more new ones than half of it holds: a reply with
 * more formulas than fit (times the styles in use) pushed its own first formulas out again before
 * they were drawn, and every formula the chat on screen had typeset with them.
 */
internal fun <T> warmInto(cache: LatexCache<T>, keys: List<LatexKey>) {
    var budget = cache.maxEntries / 2
    for (key in keys) {
        if (budget <= 0) return
        if (cache.peek(key) != null) continue
        cache.get(key)
        budget--
    }
}

/** A display formula once typeset; [drawable] is null when it could not be. */
internal class LatexDrawn(val drawable: JLatexMathDrawable?)

@Composable
fun LatexText(
    latex: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextUnit.Unspecified,
    color: Color = Color.Unspecified,
    style: TextStyle = LocalTextStyle.current
) {
    val style = style.merge(
        fontSize = fontSize,
        color = color
    )
    val density = LocalDensity.current
    val key = remember(latex, fontSize, style, density) {
        if (!fontSize.isSp) {
            null
        } else {
            LatexKey(
                latex = processLatex(latex),
                fontPx = with(density) { fontSize.toPx() },
                color = style.color.toArgb(),
                background = style.background.toArgb(),
            ).also { LatexStyles.sawDisplay(it.fontPx, it.color, it.background) }
        }
    }
    // A formula not typeset before is typeset off the main thread (G12), in a streaming reply and
    // in history alike: its source shows, quiet, until it is ready, then the formula fades in.
    // Scrolling a math-heavy chat used to typeset every formula of a reply on the frame it came in.
    var drawn by remember(key) { mutableStateOf(initialLatex(key)) }
    val fadeIn = remember(key) { drawn == null }
    if (drawn == null && key != null) {
        LaunchedEffect(key) {
            drawn = LatexDrawn(withContext(Dispatchers.Default) { displayLatexCache.get(key) })
        }
    }
    val current = drawn
    val drawable = current?.drawable
    when {
        current == null -> {
            val quiet = if (style.color.isSpecified) style.color else LocalContentColor.current
            Text(
                text = latex,
                style = style.copy(color = quiet.copy(alpha = quiet.alpha * 0.5f)),
                modifier = modifier
            )
        }

        drawable != null -> {
            val fade = remember(key) { Animatable(if (fadeIn) 0f else 1f) }
            LaunchedEffect(key) {
                if (fade.value < 1f) fade.animateTo(1f, tween(LATEX_FADE_MS))
            }
            with(density) {
                Canvas(
                    modifier = modifier
                        .size(
                            width = drawable.bounds.width().toDp(),
                            height = drawable.bounds.height().toDp()
                        )
                        .graphicsLayer { alpha = fade.value }
                        // L14-08 - rasterized math is invisible to screen readers; expose the
                        // source LaTeX (already in scope) as the semantic text.
                        .semantics { contentDescription = latex }
                ) {
                    drawable.draw(drawContext.canvas.nativeCanvas)
                }
            }
        }

        else -> {
            Text(
                text = latex,
                style = style,
                modifier = modifier
            )
        }
    }
}

/** A cached formula; null when it is to be typeset off the main thread. Never typesets here. */
internal fun initialLatex(key: LatexKey?): LatexDrawn? {
    if (key == null) return LatexDrawn(null)
    return displayLatexCache.peek(key)?.let { LatexDrawn(it.value) }
}

fun getLatexDrawable(
    latex: String,
    fontSize: Float,
    color: Int,
    background: Int
): JLatexMathDrawable? = displayLatexCache.get(LatexKey(latex, fontSize, color, background))

/**
 * 将一条行内公式按顶层运算符水平拆分为多段 Drawable，
 * 以便在文本流中换行，避免单体公式过长被挤出屏幕。
 * 拆分失败时返回空列表，调用方需自行回退。
 * Cached for the whole app: a formula is split once, not on every rebuild of its paragraph.
 */
fun splitLatex(
    latex: String,
    maxWidthPx: Float,
    fontSize: Float,
    color: Int
): List<JLatexMathDrawable> = inlineLatexCache.get(LatexKey(latex, fontSize, color, maxWidthPx = maxWidthPx))

@Composable
fun LatexDrawable(
    drawable: JLatexMathDrawable,
    modifier: Modifier = Modifier,
    semanticsLabel: String? = null
) {
    val density = LocalDensity.current
    with(density) {
        Canvas(
            modifier = modifier
                .size(
                    width = drawable.bounds.width().toDp(),
                    height = drawable.bounds.height().toDp()
                )
                // L14-08 - callers that know the source formula pass it so screen readers
                // announce the math instead of skipping it.
                .semantics { if (semanticsLabel != null) contentDescription = semanticsLabel }
        ) {
            drawable.draw(drawContext.canvas.nativeCanvas)
        }
    }
}

/** An inline formula piece; one first shown while its reply streams fades in instead of popping. */
@Composable
internal fun FadingLatexDrawable(drawable: JLatexMathDrawable, semanticsLabel: String?, fadeIn: Boolean) {
    val fade = remember { Animatable(if (fadeIn) 0f else 1f) }
    LaunchedEffect(Unit) {
        if (fade.value < 1f) fade.animateTo(1f, tween(LATEX_FADE_MS))
    }
    LatexDrawable(
        drawable = drawable,
        modifier = Modifier.graphicsLayer { alpha = fade.value },
        semanticsLabel = semanticsLabel,
    )
}

private val inlineDollarRegex = Regex("""^\$(.*?)\$""", RegexOption.DOT_MATCHES_ALL)
private val displayDollarRegex = Regex("""^\$\$(.*?)\$\$""", RegexOption.DOT_MATCHES_ALL)
private val inlineParenRegex = Regex("""^\\\((.*?)\\\)""", RegexOption.DOT_MATCHES_ALL)
private val displayBracketRegex = Regex("""^\\\[(.*?)\\\]""", RegexOption.DOT_MATCHES_ALL)

internal fun processLatex(latex: String): String {
    val trimmed = latex.trim()
    return when {
        displayDollarRegex.matches(trimmed) ->
            displayDollarRegex.find(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed

        inlineDollarRegex.matches(trimmed) ->
            inlineDollarRegex.find(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed

        displayBracketRegex.matches(trimmed) ->
            displayBracketRegex.find(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed

        inlineParenRegex.matches(trimmed) ->
            inlineParenRegex.find(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed

        else -> trimmed
    }
}
