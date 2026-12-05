package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ImageNotFound01
import me.rerere.hugeicons.stroke.Images
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.richtext.LocalImageEditAction
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.components.ui.LocalExportContext
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.modifier.shimmer
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sign
import kotlin.math.sin

internal const val IMAGE_STACK_TAG = "image_stack"
internal const val IMAGE_CARD_TAG = "image_stack_card"

private val EMPTY_DATA_IMAGE = Regex("^data:image/[^;]*;base64,\\s*$")
private val IMAGE_CARD_CORNER = 18.dp
private val FAN_NUDGE = 6.dp
private const val FAN_STEP_DEG = 5f
private const val FAN_MAX_BEHIND = 3
private const val FAN_IN_MS = 280
private const val UNKNOWN_ASPECT = 0.8f

/** An image still arriving (blank, or a data url with no bytes yet): drawn as a placeholder. */
internal fun isImageLoading(url: String): Boolean = url.isBlank() || EMPTY_DATA_IMAGE.matches(url)

/** The blocks of a message as drawn, and its images gathered into runs (see [imageLayout]). */
internal class ImageLayout(
    val blocks: List<DrawnBlock>,
    /** Each run's images, by the part index of its first image (the block that draws the run). */
    val runs: Map<Int, List<UIMessagePart.Image>>,
)

/**
 * Images side by side on screen are one block. In the owner's message his images come first, above
 * his words, which stay a bubble of their own; a reply keeps its order. Then images next to each
 * other are one run, drawn at its first image; the others are left out. A shown text, file or step
 * between them ends a run; text folding away into the steps does not.
 */
internal fun imageLayout(blocks: List<DrawnBlock>, role: MessageRole): ImageLayout {
    fun DrawnBlock.image() = ((block as? MessagePartBlock.ContentBlock)?.part as? UIMessagePart.Image)
    val ordered = if (role == MessageRole.USER) {
        val (images, rest) = blocks.partition { it.image() != null }
        images + rest
    } else {
        blocks
    }
    val kept = mutableListOf<DrawnBlock>()
    val runs = linkedMapOf<Int, MutableList<UIMessagePart.Image>>()
    var run: MutableList<UIMessagePart.Image>? = null
    for (drawn in ordered) {
        val image = drawn.image()
        if (image == null) {
            if (drawn.shown) run = null
            kept += drawn
            continue
        }
        val current = run ?: mutableListOf<UIMessagePart.Image>().also {
            runs[(drawn.block as MessagePartBlock.ContentBlock).index] = it
            kept += drawn
        }
        current += image
        run = current
    }
    return ImageLayout(kept, runs)
}

/** Within this long of being written a message still counts as arriving. */
private const val FRESH_MS = 10_000L

/** The cards fan in only for a message arriving now (streaming, or just written); an old chat opens settled. */
internal fun imageStackFresh(createdAtMs: Long, nowMs: Long, streaming: Boolean): Boolean =
    streaming || nowMs - createdAtMs in 0..FRESH_MS

/** "5 images" shows under a stack, never under a single card. */
internal fun imageCountLabelShown(count: Int): Boolean = count >= 2

/**
 * The tilt of each card behind the top one, nearest first: up to three, 5° apart. Negative leans
 * left (the owner's messages, toward the middle of the screen); a reply's stack is the mirror image.
 */
internal fun fanAngles(count: Int, leansLeft: Boolean): List<Float> =
    (1..(count - 1).coerceIn(0, FAN_MAX_BEHIND)).map { depth -> FAN_STEP_DEG * depth * if (leansLeft) -1f else 1f }

/** Each card behind is a little smaller, so its top stays under the top card's. */
private fun fanScale(depth: Int): Float = 1f - 0.04f * depth

/** The largest a card may be: one image large, a reply's at its readable size; a stack's top card. */
internal fun imageCardBounds(role: MessageRole, count: Int): DpSize = when {
    count >= 2 -> DpSize(220.dp, 280.dp)
    role == MessageRole.ASSISTANT -> DpSize(320.dp, 260.dp)
    else -> DpSize(260.dp, 320.dp)
}

/**
 * A card in the image's own shape ([aspect] = width / height), as large as [bounds] allow. A panorama
 * or a long strip is cropped rather than drawn as a sliver; an image not loaded yet is a 4:5 card.
 */
internal fun imageCardSize(aspect: Float, bounds: DpSize): DpSize {
    val ratio = if (aspect > 0f) aspect.coerceIn(0.5f, 2f) else UNKNOWN_ASPECT
    val height = bounds.width / ratio
    return if (height <= bounds.height) DpSize(bounds.width, height) else DpSize(bounds.height * ratio, bounds.height)
}

/** How far the cards behind reach past the top card's edges. */
internal data class FanOverhang(val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * The room the fan needs around a top card of [width] x [height]: each card behind turns by its
 * angle about its bottom centre, a little smaller, nudged [nudge] per step toward the fan's side.
 */
internal fun fanOverhang(width: Float, height: Float, angles: List<Float>, nudge: Float): FanOverhang {
    var minX = 0f
    var maxX = width
    var minY = 0f
    var maxY = height
    angles.forEachIndexed { i, deg ->
        val depth = i + 1
        val scale = fanScale(depth)
        val rad = Math.toRadians(deg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        val shift = nudge * depth * sign(deg)
        for (x in floatArrayOf(0f, width)) {
            for (y in floatArrayOf(0f, height)) {
                val rx = (x - width / 2f) * scale
                val ry = (y - height) * scale
                val px = width / 2f + rx * c - ry * s + shift
                val py = height + rx * s + ry * c
                minX = minOf(minX, px)
                maxX = maxOf(maxX, px)
                minY = minOf(minY, py)
                maxY = maxOf(maxY, py)
            }
        }
    }
    return FanOverhang(left = maxOf(0f, -minX), top = maxOf(0f, -minY), right = maxX - width, bottom = maxY - height)
}

/**
 * Consecutive images of a message as one block: one image is a large rounded card; two or more are a
 * fanned stack (the first on top, up to three tilted behind it) with "N images" under it. A tap
 * opens the full-screen viewer on every image of the block. Images still arriving keep a shimmer.
 */
@Composable
internal fun ImageStack(
    images: List<UIMessagePart.Image>,
    role: MessageRole,
    modifier: Modifier = Modifier,
    /** The message is arriving now: the cards fan out once (see [imageStackFresh]); else drawn settled. */
    animateIn: Boolean = false,
) {
    if (images.isEmpty()) return
    val urls = remember(images) { images.map { it.url } }
    val viewable = remember(urls) { urls.filterNot(::isImageLoading) }
    val topUrl = urls.first()
    val leansLeft = (role == MessageRole.USER) == (LocalLayoutDirection.current == LayoutDirection.Ltr)
    val angles = fanAngles(urls.size, leansLeft)
    var aspect by rememberSaveable(topUrl) { mutableFloatStateOf(0f) }
    val cardSize = imageCardSize(aspect, imageCardBounds(role, urls.size))
    val shape = RoundedCornerShape(IMAGE_CARD_CORNER)

    // The cards fan out from aligned once, as the message arrives; an old chat opens settled, and
    // nothing moves with reduced motion or in an export.
    val still = !animateIn || rememberReducedMotion() || LocalExportContext.current
    var fanned by rememberSaveable { mutableStateOf(false) }
    val fan = remember { Animatable(if (fanned || still) 1f else 0f) }
    LaunchedEffect(angles.isEmpty()) {
        if (angles.isNotEmpty() && fan.value < 1f) fan.animateTo(1f, tween(FAN_IN_MS, easing = FastOutSlowInEasing))
        if (angles.isNotEmpty()) fanned = true
    }

    var viewerOpen by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val editAction = LocalImageEditAction.current
    val description = pluralStringResource(R.plurals.chat_image_count, urls.size, urls.size)
    val openLabel = stringResource(R.string.chat_image_open)
    val editLabel = stringResource(R.string.image_edit_action)

    Column(
        modifier = modifier,
        horizontalAlignment = if (role == MessageRole.USER) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // One tap target for the whole fan: a tap on a card behind opens the images too, instead of
        // falling through to the message (which would toggle its buttons).
        Box(
            modifier = Modifier
                .testTag(IMAGE_STACK_TAG)
                .semantics { contentDescription = description }
                .combinedClickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = viewable.isNotEmpty(),
                    onClickLabel = openLabel,
                    onClick = { viewerOpen = true },
                    onLongClickLabel = editLabel,
                    onLongClick = if (editAction != null && !isImageLoading(topUrl)) {
                        { menuOpen = true }
                    } else {
                        null
                    },
                )
                .fanRoom(angles, leansLeft, FAN_NUDGE),
        ) {
            // Deepest first, so the nearest card is drawn over it.
            for (i in angles.indices.reversed()) {
                val depth = i + 1
                val deg = angles[i]
                ImageStackCard(
                    url = urls[depth],
                    shape = shape,
                    modifier = Modifier
                        .matchParentSize()
                        .graphicsLayer {
                            transformOrigin = TransformOrigin(0.5f, 1f)
                            rotationZ = deg * fan.value
                            scaleX = fanScale(depth)
                            scaleY = fanScale(depth)
                            translationX = FAN_NUDGE.toPx() * depth * sign(deg) * fan.value
                        },
                )
            }
            ImageStackCard(
                url = topUrl,
                shape = shape,
                onAspect = { aspect = it },
                modifier = Modifier
                    .size(cardSize)
                    .shadow(3.dp, shape),
            )
            if (menuOpen && editAction != null) {
                AppDropdownMenu(expanded = true, onDismissRequest = { menuOpen = false }) {
                    AppMenuItem(
                        text = { Text(editLabel) },
                        onClick = {
                            menuOpen = false
                            editAction(topUrl)
                        },
                    )
                }
            }
        }
        if (imageCountLabelShown(urls.size)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Images,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (viewerOpen) {
        // The viewer edits the image on screen, so every image of the block can be edited.
        ImagePreviewDialog(
            images = viewable,
            initialPage = 0,
            onEdit = editAction,
            onDismissRequest = { viewerOpen = false },
        )
    }
}

/** One card: the image cropped to the card, a hairline rim, a shimmer while it loads. */
@Composable
private fun ImageStackCard(
    url: String,
    shape: Shape,
    modifier: Modifier = Modifier,
    onAspect: ((Float) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val card = modifier
        .testTag(IMAGE_CARD_TAG)
        .clip(shape)
        .background(colors.surfaceVariant)
    val rim = Modifier.border(1.dp, colors.onSurface.copy(alpha = 0.12f), shape)
    if (isImageLoading(url)) {
        Box(card.shimmer(isLoading = true).then(rim))
        return
    }
    val context = LocalContext.current
    val export = LocalExportContext.current
    val request = remember(url, export) {
        ImageRequest.Builder(context)
            .data(url)
            .crossfade(if (export) 0 else 180)
            .allowHardware(!export)
            .build()
    }
    var loading by remember(url) { mutableStateOf(true) }
    var failed by remember(url) { mutableStateOf(false) }
    Box(card.shimmer(isLoading = loading).then(rim), contentAlignment = Alignment.Center) {
        AsyncImage(
            model = request,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
            onLoading = { loading = true },
            onSuccess = { state ->
                loading = false
                failed = false
                val size = state.painter.intrinsicSize
                if (size.isSpecified && size.width > 0f && size.height > 0f) onAspect?.invoke(size.width / size.height)
            },
            onError = {
                loading = false
                failed = true
            },
        )
        if (failed) {
            Icon(
                imageVector = HugeIcons.ImageNotFound01,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/**
 * Lays the stack out with room for its fan: the top card keeps to the message's side and the cards
 * behind reach toward the middle of the screen without covering what is around them.
 */
private fun Modifier.fanRoom(angles: List<Float>, leansLeft: Boolean, nudge: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val overhang = fanOverhang(placeable.width.toFloat(), placeable.height.toFloat(), angles, nudge.toPx())
    val left = ceil(overhang.left).toInt()
    val right = ceil(overhang.right).toInt()
    val top = ceil(overhang.top).toInt()
    val bottom = ceil(overhang.bottom).toInt()
    val width = (placeable.width + left + right).coerceIn(placeable.width, maxOf(placeable.width, constraints.maxWidth))
    layout(width, placeable.height + top + bottom) {
        // Too narrow for the whole fan: the top card keeps its side and the fan reaches past the edge.
        val x = if (leansLeft) width - right - placeable.width else left
        placeable.place(x.coerceIn(0, width - placeable.width), top)
    }
}
