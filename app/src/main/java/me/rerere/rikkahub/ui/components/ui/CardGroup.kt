package me.rerere.rikkahub.ui.components.ui
import me.rerere.rikkahub.ui.hooks.recordTapOrigin

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEachIndexed
import me.rerere.rikkahub.ui.theme.appSurfaces

private sealed interface CardGroupEntry {
    class Item(
        val onClick: (() -> Unit)?,
        val modifier: Modifier,
        val overlineContent: (@Composable () -> Unit)?,
        val headlineContent: @Composable () -> Unit,
        val supportingContent: (@Composable () -> Unit)?,
        val leadingContent: (@Composable () -> Unit)?,
        val trailingContent: (@Composable () -> Unit)?,
        val colors: ListItemColors?,
    ) : CardGroupEntry

    class Row(
        val title: String?,
        @param:StringRes val titleRes: Int?,
        val subtitle: String?,
        @param:StringRes val subtitleRes: Int?,
        val icon: ImageVector?,
        val tint: Int,
        val status: String?,
        val onClick: (() -> Unit)?,
        val checked: Boolean?,
        val onCheckedChange: ((Boolean) -> Unit)?,
        val destructive: Boolean,
        val enabled: Boolean,
        val alert: Boolean = false,
    ) : CardGroupEntry
}

@DslMarker
private annotation class CardGroupDsl

@CardGroupDsl
interface CardGroupScope {
    /** A free-form row: any headline, leading and trailing content, on its own tile. */
    fun item(
        onClick: (() -> Unit)? = null,
        modifier: Modifier = Modifier,
        overlineContent: (@Composable () -> Unit)? = null,
        supportingContent: (@Composable () -> Unit)? = null,
        leadingContent: (@Composable () -> Unit)? = null,
        trailingContent: (@Composable () -> Unit)? = null,
        colors: ListItemColors? = null,
        headlineContent: @Composable () -> Unit,
    )

    /** A kit row with literal text; see [AppCardRow]. */
    fun row(
        title: String,
        onClick: (() -> Unit)? = null,
        subtitle: String? = null,
        icon: ImageVector? = null,
        tint: Int = 0,
        status: String? = null,
        checked: Boolean? = null,
        onCheckedChange: ((Boolean) -> Unit)? = null,
        destructive: Boolean = false,
        enabled: Boolean = true,
        /** Something on this page needs a look: the status line turns red with a dot. */
        alert: Boolean = false,
    )

    /** A kit row whose text is read from string resources as it draws. */
    fun row(
        @StringRes title: Int,
        onClick: (() -> Unit)? = null,
        @StringRes subtitle: Int? = null,
        icon: ImageVector? = null,
        tint: Int = 0,
        status: String? = null,
        checked: Boolean? = null,
        onCheckedChange: ((Boolean) -> Unit)? = null,
        destructive: Boolean = false,
        enabled: Boolean = true,
        /** Something on this page needs a look: the status line turns red with a dot. */
        alert: Boolean = false,
    )
}

private class CardGroupScopeImpl : CardGroupScope {
    val entries = mutableListOf<CardGroupEntry>()

    override fun item(
        onClick: (() -> Unit)?,
        modifier: Modifier,
        overlineContent: (@Composable () -> Unit)?,
        supportingContent: (@Composable () -> Unit)?,
        leadingContent: (@Composable () -> Unit)?,
        trailingContent: (@Composable () -> Unit)?,
        colors: ListItemColors?,
        headlineContent: @Composable () -> Unit,
    ) {
        entries += CardGroupEntry.Item(
            onClick, modifier, overlineContent, headlineContent, supportingContent, leadingContent, trailingContent, colors,
        )
    }

    override fun row(
        title: String,
        onClick: (() -> Unit)?,
        subtitle: String?,
        icon: ImageVector?,
        tint: Int,
        status: String?,
        checked: Boolean?,
        onCheckedChange: ((Boolean) -> Unit)?,
        destructive: Boolean,
        enabled: Boolean,
        alert: Boolean,
    ) {
        entries += CardGroupEntry.Row(
            title, null, subtitle, null, icon, tint, status, onClick, checked, onCheckedChange, destructive, enabled, alert,
        )
    }

    override fun row(
        title: Int,
        onClick: (() -> Unit)?,
        subtitle: Int?,
        icon: ImageVector?,
        tint: Int,
        status: String?,
        checked: Boolean?,
        onCheckedChange: ((Boolean) -> Unit)?,
        destructive: Boolean,
        enabled: Boolean,
        alert: Boolean,
    ) {
        entries += CardGroupEntry.Row(
            null, title, null, subtitle, icon, tint, status, onClick, checked, onCheckedChange, destructive, enabled, alert,
        )
    }
}

/**
 * A titled group of rows. Each row is its own card-coloured tile with a 2dp gap of the page
 * between tiles; the group keeps its outer rounded corners (the first tile's top, the last
 * tile's bottom) and the corners between tiles are small.
 */
@Composable
fun AppCardGroup(
    modifier: Modifier = Modifier,
    title: String? = null,
    content: CardGroupScope.() -> Unit,
) {
    CardGroupFrame(modifier = modifier, title = title, content = content)
}

/** The gap of page colour between two tiles of a group. */
internal val GroupTileGap = 2.dp

private val GroupInnerCorner = CornerSize(4.dp)

/** The shape of tile [index] of [count]: [outer]'s corners on the group's edges, small ones between. */
internal fun groupTileShape(index: Int, count: Int, outer: CornerBasedShape): CornerBasedShape {
    val first = index == 0
    val last = index == count - 1
    return outer.copy(
        topStart = if (first) outer.topStart else GroupInnerCorner,
        topEnd = if (first) outer.topEnd else GroupInnerCorner,
        bottomEnd = if (last) outer.bottomEnd else GroupInnerCorner,
        bottomStart = if (last) outer.bottomStart else GroupInnerCorner,
    )
}

/**
 * A tile's card fill with a hairline edge in both modes: tiles have no shadow to lift them, and
 * a card barely parts from the page (light #FCFBF7 on #F4F1EA, or dark on near-black).
 */
@Composable
internal fun Modifier.groupTile(shape: Shape): Modifier {
    val surfaces = MaterialTheme.appSurfaces
    return this
        .clip(shape)
        .background(surfaces.card)
        .border(Dp.Hairline, surfaces.cardBorder, shape)
}

@Composable
private fun CardGroupFrame(
    modifier: Modifier,
    title: String?,
    content: CardGroupScope.() -> Unit,
) {
    // The scope is reused across recompositions: dense pages (30+ toggles) otherwise
    // allocated a scope and every row record on each parent recomposition.
    val scope = remember { CardGroupScopeImpl() }
    scope.entries.clear()
    scope.content()

    Column(modifier = modifier) {
        if (title != null) AppSectionHeader(text = title)
        val outer = MaterialTheme.shapes.large
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(GroupTileGap),
        ) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                val count = scope.entries.size
                scope.entries.fastForEachIndexed { index, entry ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .groupTile(groupTileShape(index, count, outer)),
                    ) {
                        when (entry) {
                            is CardGroupEntry.Item -> FreeFormRow(entry)
                            is CardGroupEntry.Row -> AppCardRow(
                                title = entry.titleRes?.let { stringResource(it) } ?: entry.title.orEmpty(),
                                subtitle = entry.subtitleRes?.let { stringResource(it) } ?: entry.subtitle,
                                icon = entry.icon,
                                tint = entry.tint,
                                status = entry.status,
                                onClick = entry.onClick,
                                checked = entry.checked,
                                onCheckedChange = entry.onCheckedChange,
                                destructive = entry.destructive,
                                enabled = entry.enabled,
                                alert = entry.alert,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FreeFormRow(item: CardGroupEntry.Item) {
    ListItem(
        headlineContent = item.headlineContent,
        modifier = item.modifier
            .fillMaxWidth()
            .then(if (item.onClick != null) Modifier.recordTapOrigin().clickable(onClick = item.onClick) else Modifier),
        overlineContent = item.overlineContent,
        supportingContent = item.supportingContent,
        leadingContent = item.leadingContent,
        trailingContent = item.trailingContent,
        colors = item.colors ?: ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}
