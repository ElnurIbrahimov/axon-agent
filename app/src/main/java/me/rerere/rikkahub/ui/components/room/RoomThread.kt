package me.rerere.rikkahub.ui.components.room

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.rikkahub.R
import kotlin.uuid.Uuid

/** How one list item sits in a room thread. */
data class RoomThreadDecor(
    /** A hand-off reply: the colleague who asked (draws the connector). */
    val askedBy: Uuid? = null,
    /** The first item of a folded run of agent-to-agent talk: the row that opens it. */
    val foldHeader: SideTalk? = null,
    /** Hidden inside a closed fold. */
    val folded: Boolean = false,
)

/**
 * A run of agent-to-agent talk: who took part, how many messages, keyed by its first message.
 * [live]: the round that wrote it is still running. [pinned]: a message in it waits for the
 * owner's OK, so it cannot fold.
 */
data class SideTalk(
    val key: Uuid,
    val members: List<Uuid>,
    val count: Int,
    val live: Boolean = false,
    val pinned: Boolean = false,
)

/**
 * The thread shape of a room transcript. A run of hand-off replies in a row (a lead's comeback
 * counts as one) is side talk. Past [FOLD_AFTER] messages it folds behind one row once its round
 * is over, except its last message, which stays as the outcome; a shorter run, like a push back
 * and its comeback, always shows. A run stays open while it is written (it starts after liveFrom,
 * or one of its messages is in liveIds), while a message in it waits for an approval, or once the
 * owner opened it. A message in keep (a lone dissent) never folds.
 */
object RoomThread {

    /** Side talk up to this many messages always shows: watching them argue it out is the point. */
    const val FOLD_AFTER = 4

    /** Whether a run of [count] side-talk messages folds once its round is over. */
    fun folds(count: Int): Boolean = count > FOLD_AFTER

    fun decorate(
        messages: List<UIMessage>,
        liveFrom: Int,
        liveIds: Set<Uuid>,
        opened: Set<Uuid>,
        keep: Set<Uuid> = emptySet(),
    ): List<RoomThreadDecor> {
        val decor = MutableList(messages.size) { RoomThreadDecor() }
        messages.forEachIndexed { index, message ->
            asker(message)?.let { decor[index] = decor[index].copy(askedBy = it) }
        }
        var i = 0
        while (i < messages.size) {
            if (asker(messages[i]) == null) {
                i++
                continue
            }
            var end = i
            while (end + 1 < messages.size && asker(messages[end + 1]) != null) end++
            val runLength = end - i + 1
            if (folds(runLength)) {
                val members = (i..end).flatMap { listOfNotNull(asker(messages[it]), messages[it].speakerId) }.distinct()
                val key = messages[i].id
                val live = i > liveFrom || (i..end).any { messages[it].id in liveIds }
                val pinned = (i..end).any { k -> messages[k].parts.any { it is UIMessagePart.Tool && it.isPending } }
                val open = live || pinned || key in opened
                decor[i] = decor[i].copy(foldHeader = SideTalk(key, members, runLength, live, pinned))
                // The last message is the outcome and always shows; so does a lone dissent.
                for (k in i until end) decor[k] = decor[k].copy(folded = !open && messages[k].id !in keep)
            }
            i = end + 1
        }
        return decor
    }

    /**
     * The colleague a hand-off reply (or a lead's comeback to a push back, or an answer to a
     * dissenter's case) answers; null for any other message.
     */
    fun asker(message: UIMessage): Uuid? {
        if (message.role != MessageRole.ASSISTANT) return null
        val turn = message.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().firstOrNull { it.reason in ANSWERS }
            ?: return null
        return turn.addressedBy?.let { raw ->
            try {
                Uuid.parse(raw)
            } catch (notAnId: IllegalArgumentException) {
                null
            }
        }
    }

    /** The recorded wake reasons of a reply that answers a colleague: a hand-off, a comeback, "Hear X out". */
    private val ANSWERS = setOf("handoff", "comeback", "hear_out_reply")
}

/**
 * A thin line in the gap above a hand-off reply, from the asker's colour to the replier's, down
 * the gutter under the two faces.
 */
object RoomThreadConnector {
    fun Modifier.connector(from: Color?, to: Color?, gap: Dp = 20.dp): Modifier {
        if (from == null || to == null) return this
        return drawBehind {
            val x = (ROOM_FACE / 2).toPx()
            val end = gap.toPx() + 4.dp.toPx()
            drawLine(
                brush = Brush.verticalGradient(listOf(from.copy(alpha = 0.55f), to.copy(alpha = 0.55f)), startY = 0f, endY = end),
                start = Offset(x, 0f),
                end = Offset(x, end),
                strokeWidth = 1.5.dp.toPx(),
            )
        }
    }
}

/** "Marianne and Rex worked it out · 3 ▸" */
@Composable
fun SideTalkRow(talk: SideTalk, roster: RoomRoster, open: Boolean, live: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val peers = talk.members.mapNotNull { roster.peer(it) }
    val turn by animateFloatAsState(if (open) 90f else 0f, me.rerere.rikkahub.ui.theme.AppMotion.current.fastSpatial(), label = "sideTalkChevron")
    Surface(onClick = onToggle, color = Color.Transparent, modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(vertical = 8.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy((-6).dp)) {
                peers.take(3).forEach { peer ->
                    AgentFace(peer = peer, size = 18.dp)
                }
            }
            val names = buildAnnotatedString {
                peers.forEachIndexed { index, peer ->
                    if (index > 0) append(if (index == peers.lastIndex) " & " else ", ")
                    withStyle(SpanStyle(color = peer.ink.ink, fontWeight = FontWeight.SemiBold)) { append(peer.name) }
                }
                append(" ")
                append(stringResource(if (live) R.string.room_side_talk_live else R.string.room_side_talk_done))
                append(" · ")
                append(talk.count.toString())
            }
            Text(text = names, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Icon(
                imageVector = HugeIcons.ArrowRight01,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(14.dp)
                    .rotate(turn),
            )
        }
    }
}
