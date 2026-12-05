package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.overlay.AxonOrb
import me.rerere.rikkahub.ui.overlay.OrbState
import me.rerere.rikkahub.ui.theme.DefaultChatFonts
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.theme.messageTextStyle

/**
 * Shares a reply as a Clay image card. The chat list provides it (it knows the question and the
 * model); null anywhere else, where the message menu leaves the row out.
 */
val LocalShareReplyImage = compositionLocalOf<((UIMessage) -> Unit)?> { null }

/** The card's width; drawn at the screen's density, so about 1,200 px on a phone. */
val ReplyShareCardWidth: Dp = 400.dp

/**
 * One reply as a card worth posting: paper with a faint grain, the question as a small grey line,
 * the answer in the reply serif, then a hairline and a footer with the Axon orb, the model and the
 * day. Drawn in the app's own theme, light or dark.
 */
@Composable
fun ReplyShareCard(
    answer: String,
    modifier: Modifier = Modifier,
    question: String? = null,
    modelName: String? = null,
    date: String? = null,
) {
    val paper = MaterialTheme.colorScheme.background
    val ink = MaterialTheme.colorScheme.onSurface
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = modifier
            .background(paper)
            .paperGrain(ink)
            .padding(horizontal = 32.dp, vertical = 36.dp),
    ) {
        if (!question.isNullOrBlank()) {
            Text(
                text = question,
                style = MaterialTheme.typography.bodyMedium,
                color = quiet,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Box(Modifier.height(18.dp))
        }
        MarkdownBlock(
            content = answer,
            style = DefaultChatFonts.messageTextStyle(
                base = MaterialTheme.typography.bodyLarge.copy(color = ink),
                isUser = false,
                fontSizeRatio = 1f,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        Box(Modifier.height(28.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MaterialTheme.appSurfaces.hairline),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AxonOrb(state = OrbState.IDLE, size = 24.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.titleSmall,
                    color = ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!modelName.isNullOrBlank()) {
                    Text(
                        text = modelName,
                        style = MaterialTheme.typography.labelMedium,
                        color = quiet,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!date.isNullOrBlank()) {
                Text(
                    text = date,
                    style = MaterialTheme.typography.labelMedium,
                    color = quiet,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * A paper grain: a few thousand faint specks of ink, always in the same places (seeded), and a
 * soft darkening toward the edges. Cheap enough for a one-off bitmap; never drawn in the chat.
 */
private fun Modifier.paperGrain(ink: Color): Modifier = this.drawBehind {
    val random = java.util.Random(PAPER_SEED)
    val specks = (size.width * size.height / 700f).toInt().coerceIn(0, 9_000)
    val buckets = List(3) { ArrayList<Offset>(specks / 3 + 1) }
    repeat(specks) {
        buckets[random.nextInt(3)].add(Offset(random.nextFloat() * size.width, random.nextFloat() * size.height))
    }
    val speck = 1.1.dp.toPx()
    buckets.forEachIndexed { index, points ->
        drawPoints(
            points = points,
            pointMode = PointMode.Points,
            color = ink.copy(alpha = 0.025f + 0.02f * index),
            strokeWidth = speck,
            cap = StrokeCap.Round,
        )
    }
    drawRect(
        brush = Brush.radialGradient(
            0.6f to Color.Transparent,
            1f to ink.copy(alpha = 0.05f),
            center = center,
            radius = maxOf(size.width, size.height) * 0.75f,
        ),
    )
}

private const val PAPER_SEED = 0x41584F4EL
