package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.cost.CostEngine
import me.rerere.rikkahub.data.ai.cost.CostTokens
import me.rerere.rikkahub.ui.components.message.tools.humanToolName
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.overlay.AxonOrb
import me.rerere.rikkahub.ui.overlay.OrbState
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

/**
 * Live figures for a reply while it is written: how soon the first word came, how fast words
 * arrive now (over the last few seconds, so a pause for a tool does not drag the figure), and
 * when to stop measuring it.
 */
internal class StreamHealthMeter(private val windowMs: Long = 3_000L) {
    private val samples = ArrayDeque<Pair<Long, Int>>()
    private var startMs: Long? = null
    private var messageId: Any? = null
    private var baseWords: Int? = null
    private var firstWordMs: Long? = null

    fun start(nowMs: Long) {
        startMs = nowMs
        messageId = null
        baseWords = null
        firstWordMs = null
        samples.clear()
    }

    /**
     * [words] is the word count of message [id] now. Words the message held when the turn began
     * (a Continue) don't count; a different message (the new reply, or a regenerated version)
     * counts from zero, as does text that was replaced by shorter text.
     */
    fun sample(nowMs: Long, id: Any?, words: Int) {
        val first = baseWords == null
        if (first || id != messageId || words < (baseWords ?: 0)) {
            baseWords = if (first) words else 0
            messageId = id
            samples.clear()
        }
        val base = baseWords ?: 0
        if (firstWordMs == null && words > base) firstWordMs = nowMs
        samples.addLast(nowMs to words)
        while (samples.size > 2 && nowMs - samples.first().first > windowMs) samples.removeFirst()
    }

    /** Milliseconds from the start to the first new word; null until it comes. */
    fun firstWordAfterMs(): Long? {
        val first = firstWordMs ?: return null
        return first - (startMs ?: return null)
    }

    /** Words a second over the last few seconds; null while nothing new arrives. */
    fun wordsPerSecond(): Double? {
        if (samples.size < 2) return null
        val (t0, w0) = samples.first()
        val (t1, w1) = samples.last()
        val dt = t1 - t0
        if (dt < 500 || w1 <= w0) return null
        return (w1 - w0) * 1000.0 / dt
    }
}

/** Counts words without splitting the text into a list (it is sampled twice a second). */
internal fun countWords(text: CharSequence): Int {
    var count = 0
    var inWord = false
    for (c in text) {
        if (c.isWhitespace()) {
            inWord = false
        } else if (!inWord) {
            inWord = true
            count++
        }
    }
    return count
}

/** The tools of the reply that have not finished, in order. */
internal fun unfinishedTools(message: UIMessage?): List<UIMessagePart.Tool> =
    message?.takeIf { it.role == MessageRole.ASSISTANT }
        ?.parts
        ?.filterIsInstance<UIMessagePart.Tool>()
        ?.filter { !it.isExecuted }
        .orEmpty()

/** One reading of the line; formatted by [StreamHealthLine]. */
data class StreamHealth(
    val firstWordMs: Long? = null,
    val wordsPerSecond: Double? = null,
    /** The human name of the tool it waits on, and how many more run beside it. */
    val waitingOn: String? = null,
    val alsoRunning: Int = 0,
    val waitingForApproval: Boolean = false,
    val waitingMs: Long? = null,
    /** The model writing the reply, when it is not the chat's own (a fallback or a switch). */
    val otherModel: String? = null,
    /** What the reply has cost so far, estimated from the model's prices; null when it has none. */
    val costUsd: Double? = null,
)

internal fun readStreamHealth(
    meter: StreamHealthMeter,
    reply: UIMessage?,
    nowMs: Long,
    otherModel: String?,
    /** The model writing [reply], for the running cost; null shows no cost. */
    model: Model? = null,
): StreamHealth {
    val words = reply?.takeIf { it.role == MessageRole.ASSISTANT }?.let { countWords(it.toText()) } ?: 0
    meter.sample(nowMs, reply?.id, words)
    val tools = unfinishedTools(reply)
    val waiting = tools.firstOrNull()
    val startedAt = waiting?.executionStartedAt
    return StreamHealth(
        firstWordMs = meter.firstWordAfterMs(),
        wordsPerSecond = meter.wordsPerSecond(),
        waitingOn = waiting?.let { humanToolName(it.toolName) },
        alsoRunning = (tools.size - 1).coerceAtLeast(0),
        waitingForApproval = waiting?.isPending == true,
        waitingMs = startedAt?.let { (nowMs - it).coerceAtLeast(0L) },
        otherModel = otherModel,
        costUsd = liveReplyCostUsd(reply, model),
    )
}

/**
 * Samples the reply twice a second until cancelled, from the start of the turn: the chat list
 * runs it for as long as a turn is loading, so scrolling the line away does not restart it.
 */
internal suspend fun trackStreamHealth(
    reply: () -> UIMessage?,
    otherModel: (UIMessage?) -> String?,
    onReading: (StreamHealth) -> Unit,
    /** The model that writes a reply, for its running cost. */
    model: (UIMessage?) -> Model? = { null },
) {
    val meter = StreamHealthMeter()
    meter.start(System.currentTimeMillis())
    while (true) {
        val message = reply()
        onReading(readStreamHealth(meter, message, System.currentTimeMillis(), otherModel(message), model(message)))
        delay(500)
    }
}

/** The model of [reply] when it is not the chat's own, by name. */
internal fun otherModelName(reply: UIMessage?, chatModelId: Uuid?, modelName: (Uuid) -> String?): String? =
    reply?.takeIf { it.role == MessageRole.ASSISTANT }?.modelId
        ?.takeIf { it != chatModelId }
        ?.let(modelName)

/**
 * Output tokens in [text], estimated without a tokenizer: about four characters a token, and one
 * a token for CJK characters (which tokenizers mostly keep whole).
 */
internal fun estimateOutputTokens(text: CharSequence): Long {
    var cjk = 0L
    var other = 0L
    for (c in text) {
        if (c.code in 0x2E80..0x9FFF || c.code in 0xAC00..0xD7AF || c.code in 0xF900..0xFAFF) cjk++ else other++
    }
    return cjk + (other + 3) / 4
}

/**
 * What [reply] has cost so far, at [model]'s prices: everything it wrote (text, thinking and tool
 * calls) at the output price, counted from the words when the provider has not reported more,
 * plus the prompt once the provider reports it. A provider's own figure wins when it is higher.
 * Null when the model has no output price or nothing was written yet.
 */
internal fun liveReplyCostUsd(reply: UIMessage?, model: Model?): Double? {
    if (reply == null || model == null || reply.role != MessageRole.ASSISTANT) return null
    val outPrice = model.priceCompletionPerToken ?: return null
    val estimatedTokens = reply.parts.sumOf { part ->
        when (part) {
            is UIMessagePart.Text -> estimateOutputTokens(part.text)
            is UIMessagePart.Reasoning -> estimateOutputTokens(part.reasoning)
            is UIMessagePart.Tool -> estimateOutputTokens(part.input)
            else -> 0L
        }
    }
    val usage = reply.usage
    val outputTokens = maxOf(estimatedTokens, usage?.completionTokens?.toLong() ?: 0L)
    if (outputTokens <= 0L) return null
    val promptUsd = usage?.let {
        CostEngine.estimate(
            CostTokens(
                promptTokens = it.promptTokens.toLong(),
                cachedTokens = it.cachedTokens.toLong(),
                cacheWriteTokens = it.cacheWriteTokens.toLong(),
                cacheWrite1hTokens = it.cacheWrite1hTokens.toLong(),
            ),
            model,
        )?.usd
    } ?: 0.0
    val estimate = promptUsd + outputTokens * outPrice
    return maxOf(estimate, usage?.cost ?: 0.0)
}

/**
 * A running cost with a steady number of decimals, so its digits roll instead of the figure
 * changing length: "$0.0031", "$0.4120", "$1.27"; "<$0.0001" for a positive cost below that.
 * Built by hand, not with String.format: a composable may not read the locale unobserved.
 */
internal fun formatLiveUsd(usd: Double): String {
    if (usd <= 0.0) return "$0"
    val decimals = if (usd < 0.99995) 4 else 2
    val rounded = BigDecimal(usd).setScale(decimals, RoundingMode.HALF_UP)
    if (rounded.signum() == 0) return "<$0.0001"
    return "$" + rounded.toPlainString()
}

/** One piece of the line: plain words, or a figure whose digits roll when it changes. */
internal data class HealthSegment(val text: String, val figure: Boolean = false)

/** Splits [template] (a string resource formatted with [FIGURE_SLOT]) around its figure. */
internal fun figureSegments(template: String, figure: String): List<HealthSegment> {
    val at = template.indexOf(FIGURE_SLOT)
    if (at < 0) return listOf(HealthSegment(template))
    return listOfNotNull(
        template.substring(0, at).takeIf { it.isNotEmpty() }?.let { HealthSegment(it) },
        HealthSegment(figure, figure = true),
        template.substring(at + FIGURE_SLOT.length).takeIf { it.isNotEmpty() }?.let { HealthSegment(it) },
    )
}

/** Stands in for a figure while its string resource is formatted (an invisible separator). */
internal val FIGURE_SLOT: String = Char(0x2063).toString()

private const val SEPARATOR = " · "

/** How long one digit takes to roll to the next. */
private const val DIGIT_ROLL_MS = 220

/**
 * A quiet line under a reply being written: "◉ 0.9 s to first word · 42 words/s · ≈ $0.0031",
 * or "Waiting on Web search · 6 s" with a hairline sweeping under it while a tool runs, plus the
 * model when it is not the chat's own. Figures are tabular and roll digit by digit, so the line
 * never jitters as it updates. Shown with the reply stats (Display: token usage).
 */
@Composable
fun StreamHealthLine(
    health: StreamHealth,
    modifier: Modifier = Modifier,
    /** The small orb before the figures; off while the bigger working orb is still on screen. */
    leadingOrb: Boolean = true,
) {
    val parts = mutableListOf<List<HealthSegment>>()
    val waitingOn = health.waitingOn
    if (waitingOn != null) {
        val name = if (health.alsoRunning > 0) "$waitingOn +${health.alsoRunning}" else waitingOn
        val words = if (health.waitingForApproval) {
            stringResource(R.string.stream_health_needs_approval, name)
        } else {
            stringResource(R.string.stream_health_waiting_on, name)
        }
        parts.add(listOf(HealthSegment(words)))
        health.waitingMs?.takeIf { it >= 1_000L }?.let { parts.add(listOf(HealthSegment(seconds(it), figure = true))) }
    } else {
        health.firstWordMs?.let {
            parts.add(figureSegments(stringResource(R.string.stream_health_first_word, FIGURE_SLOT), seconds(it)))
        }
        health.wordsPerSecond?.let {
            parts.add(figureSegments(stringResource(R.string.stream_health_speed, FIGURE_SLOT), it.roundToInt().toString()))
        }
    }
    health.costUsd?.takeIf { it > 0.0 }?.let {
        parts.add(figureSegments(stringResource(R.string.stream_health_cost, FIGURE_SLOT), formatLiveUsd(it)))
    }
    health.otherModel?.let { parts.add(listOf(HealthSegment(stringResource(R.string.stream_health_model, it)))) }
    if (parts.isEmpty()) return

    val reducedMotion = rememberReducedMotion()
    // Full ink (it was 75%, about 3.2:1 on paper): small text needs 4.5:1.
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
    val waiting = waitingOn != null
    // While a tool runs a hairline sweeps under the line; with reduced motion it holds still.
    val sweep = if (waiting && !reducedMotion) rememberSweepPhase() else null
    val track = MaterialTheme.colorScheme.outlineVariant
    val accent = MaterialTheme.colorScheme.primary
    Row(
        modifier = modifier
            .then(
                if (waiting) {
                    Modifier.drawBehind {
                        val stroke = 1.dp.toPx()
                        val y = size.height - stroke / 2f
                        drawLine(track, Offset(0f, y), Offset(size.width, y), strokeWidth = stroke)
                        val phase = sweep?.value ?: return@drawBehind
                        val band = size.width * 0.35f
                        val x = -band + (size.width + band) * phase
                        drawRect(
                            brush = Brush.horizontalGradient(
                                0f to accent.copy(alpha = 0f),
                                0.5f to accent,
                                1f to accent.copy(alpha = 0f),
                                startX = x,
                                endX = x + band,
                            ),
                            topLeft = Offset(x, size.height - stroke),
                            size = Size(band, stroke),
                        )
                    }
                } else {
                    Modifier
                },
            )
            .padding(bottom = if (waiting) 5.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!waiting && leadingOrb) {
            // The same orb that worked before the first word, small, leading the live figures.
            AxonOrb(
                state = OrbState.WORKING,
                size = 12.dp,
                modifier = Modifier.padding(end = 6.dp),
            )
        }
        parts.forEachIndexed { index, segments ->
            if (index > 0) Text(text = SEPARATOR, style = style, color = color, maxLines = 1, softWrap = false)
            segments.forEach { segment ->
                if (segment.figure) {
                    RollingFigure(text = segment.text, style = style, color = color, reducedMotion = reducedMotion)
                } else {
                    Text(text = segment.text, style = style, color = color, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

/** Where the sweep is (0..1) along the hairline; read while drawing, so only the line redraws. */
@Composable
private fun rememberSweepPhase(): State<Float> {
    val transition = rememberInfiniteTransition(label = "waitSweep")
    return transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_400, easing = LinearEasing), RepeatMode.Restart),
        label = "waitSweepPhase",
    )
}

/**
 * A figure whose digits roll, each on its own, when it changes: up as a digit grows, down as it
 * falls. Digits are keyed from the right, so "9.9 s" turning "10 s" rolls the units in place.
 */
@Composable
private fun RollingFigure(text: String, style: TextStyle, color: Color, reducedMotion: Boolean) {
    if (reducedMotion) {
        Text(text = text, style = style, color = color, maxLines = 1, softWrap = false)
        return
    }
    Row {
        val length = text.length
        text.forEachIndexed { index, char ->
            key(length - index) {
                if (char.isDigit()) {
                    AnimatedContent(
                        targetState = char,
                        transitionSpec = {
                            val up = targetState > initialState
                            (
                                slideInVertically(tween(DIGIT_ROLL_MS)) { h -> if (up) h else -h } +
                                    fadeIn(tween(DIGIT_ROLL_MS))
                                ) togetherWith (
                                slideOutVertically(tween(DIGIT_ROLL_MS)) { h -> if (up) -h else h } +
                                    fadeOut(tween(DIGIT_ROLL_MS / 2))
                                )
                        },
                        label = "healthDigit",
                    ) { digit ->
                        Text(text = digit.toString(), style = style, color = color, maxLines = 1, softWrap = false)
                    }
                } else {
                    Text(text = char.toString(), style = style, color = color, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

// Built by hand, not with String.format: a composable may not read the locale unobserved.
internal fun seconds(ms: Long): String =
    if (ms < 10_000L) "${ms / 1000}.${(ms % 1000) / 100} s" else "${ms / 1000} s"
