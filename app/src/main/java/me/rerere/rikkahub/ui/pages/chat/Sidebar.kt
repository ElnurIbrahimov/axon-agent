package me.rerere.rikkahub.ui.pages.chat
import me.rerere.hugeicons.stroke.Pin
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.combinedClickable

import androidx.annotation.StringRes
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.modifier.pressScale
import androidx.compose.runtime.remember
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.Bookshelf01
import me.rerere.hugeicons.stroke.Book02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.History
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.LanguageCircle
import me.rerere.hugeicons.stroke.ListTodo
import me.rerere.hugeicons.stroke.LookTop
import me.rerere.hugeicons.stroke.MoreHorizontal
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.hugeicons.stroke.MessageSearch01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.hugeicons.stroke.Sun01
import me.rerere.hugeicons.stroke.UserGroup
import me.rerere.hugeicons.stroke.UserMultiple
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.theme.appSurfaces

internal data class SidebarDestination(@param:StringRes val label: Int, val icon: ImageVector, val screen: Screen)

/** The page rows under the search, Today first; the last row, More, opens [SidebarMoreSheet]. */
internal val sidebarRows = listOf(
    // Today and Runs are tabs of one Activity page (Timeline is its third); Research is the
    // Runs tab's Research chip.
    SidebarDestination(R.string.today_title, HugeIcons.Sun01, Screen.Today),
    SidebarDestination(R.string.hub_tab_runs, HugeIcons.Robot01, Screen.SettingAgentActivity),
    SidebarDestination(R.string.library_title, HugeIcons.Bookshelf01, Screen.Library()),
)

/**
 * Every page that left the sidebar, one tap away under More. History, Timeline, Commitments and
 * Journal are reached from the Activity page (its tabs and its Due/Calls links).
 */
internal val sidebarMoreDestinations = listOf(
    SidebarDestination(R.string.drawer_tile_stats, HugeIcons.ChartColumn, Screen.Stats),
    // People have faces, not the brain glyph Memory and Models use.
    SidebarDestination(R.string.drawer_tile_people, HugeIcons.UserMultiple, Screen.Entities),
    SidebarDestination(R.string.ideas_title, HugeIcons.Idea01, Screen.Ideas),
    SidebarDestination(R.string.drawer_tile_translate, HugeIcons.LanguageCircle, Screen.Translator),
    SidebarDestination(R.string.drawer_tile_images, HugeIcons.Image02, Screen.ImageGen),
    SidebarDestination(R.string.drawer_tile_assistants, HugeIcons.LookTop, Screen.Assistant),
)

/** The assistant's name in serif, with a chevron that says it opens; tap it to switch assistant. */
@Composable
internal fun SidebarHeader(assistantName: String, onPickAssistant: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 4.dp)
            .clip(MaterialTheme.shapes.small)
            .clickable(onClickLabel = stringResource(R.string.drawer_switch_assistant), onClick = onPickAssistant)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = assistantName,
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Icon(
            HugeIcons.ArrowDown01,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The bar under the chats: the profile (avatar, then the nickname, which opens the nickname
 * editor) and the settings gear on the left, the big "New chat" pill on the right.
 */
@Composable
internal fun SidebarBottomBar(
    nickname: String,
    avatar: @Composable () -> Unit,
    onEditNickname: () -> Unit,
    onOpenSettings: () -> Unit,
    onNewChat: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            avatar()
            Text(
                text = nickname,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .clip(MaterialTheme.shapes.small)
                    .clickable(onClickLabel = stringResource(R.string.accessibility_edit_nickname), onClick = onEditNickname)
                    // A 48dp target around the 24dp line.
                    .padding(vertical = 12.dp),
            )
            IconButton(onClick = onOpenSettings) {
                Icon(HugeIcons.Settings03, contentDescription = stringResource(R.string.settings))
            }
        }
        SidebarNewChatButton(onClick = onNewChat)
    }
}

/**
 * The "New chat" pill in the brand's terracotta. It used to be filled with the text colour: a
 * black pill in light and the brightest white object on screen in dark, louder than anything
 * else for an action the chat header also has.
 */
@Composable
internal fun SidebarNewChatButton(onClick: () -> Unit) {
    val haptics = rememberAppHaptics()
    Surface(
        onClick = {
            haptics.confirm()
            onClick()
        },
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
    ) {
        Row(
            modifier = Modifier
                .height(48.dp)
                .padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(HugeIcons.Add01, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                stringResource(R.string.drawer_new_chat),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * The chat title filter on a raised field. The way into the full-text search sits inside the
 * field, at its end (and on the keyboard's search key), instead of a second row of search under
 * it; with words typed it opens already searching them.
 */
@Composable
internal fun SidebarSearch(query: String, onQueryChange: (String) -> Unit, onSearchEverything: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val everything = if (query.isBlank()) {
        stringResource(R.string.drawer_search_everything)
    } else {
        stringResource(R.string.drawer_search_messages_for, query.trim().take(40))
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.appSurfaces.raised)
            .padding(start = 12.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(HugeIcons.Search01, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearchEverything() }),
            modifier = Modifier
                .weight(1f)
                .padding(start = 4.dp)
                .padding(vertical = 12.dp),
            decorationBox = { inner ->
                if (query.isEmpty()) {
                    Text(
                        text = stringResource(R.string.chat_drawer_search_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                inner()
            },
        )
        if (query.isNotEmpty()) {
            IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(36.dp)) {
                Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.cancel), modifier = Modifier.size(16.dp))
            }
        }
        IconButton(onClick = onSearchEverything, modifier = Modifier.size(40.dp)) {
            Icon(
                HugeIcons.MessageSearch01,
                contentDescription = everything,
                modifier = Modifier.size(20.dp),
                // Words typed: the way on lights up in the accent.
                tint = if (query.isBlank()) colors.onSurfaceVariant else MaterialTheme.appSurfaces.onAccentContainer,
            )
        }
    }
}

/** A quiet page row: icon and label, a 48dp target, a soft press highlight that gives a little. */
@Composable
internal fun SidebarRow(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .pressScale(interaction)
            .clip(MaterialTheme.shapes.small)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text = label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
internal fun SidebarNavRows(navController: Navigator, onMore: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val pins by remember { SidebarPins.pins(context) }.collectAsState()
    Column {
        (sidebarRows + pinnedDestinations(pins.orEmpty(), sidebarMoreDestinations)).forEach { destination ->
            SidebarRow(
                icon = destination.icon,
                label = stringResource(destination.label),
                onClick = { navController.navigate(destination.screen) },
            )
        }
        SidebarRow(icon = HugeIcons.MoreHorizontal, label = stringResource(R.string.drawer_tile_more), onClick = onMore)
    }
}

/** One More tile: a page to open (long-press pins it to the sidebar), or an action. */
private class MoreTile(
    @param:StringRes val label: Int,
    val icon: ImageVector,
    val screen: Screen?,
    val onClick: () -> Unit,
)

/**
 * The More sheet's tiles. [onNewRoom], when given, adds a "New room" tile: the drawer shows no
 * Rooms header while there are no rooms, so this is where the first one starts.
 */
@Composable
internal fun SidebarMoreList(navController: Navigator, onPicked: () -> Unit, onNewRoom: (() -> Unit)? = null) {
    // Two columns of tiles, each icon on its own soft tint, so the eye finds a page by colour
    // and shape instead of reading down a long list.
    val surfaces = MaterialTheme.appSurfaces
    val context = androidx.compose.ui.platform.LocalContext.current
    val pins by remember { SidebarPins.pins(context) }.collectAsState()
    val haptics = me.rerere.rikkahub.ui.components.ui.rememberAppHaptics()
    val tiles = sidebarMoreDestinations.map { destination ->
        MoreTile(destination.label, destination.icon, destination.screen) {
            navController.navigate(destination.screen)
            onPicked()
        }
    } + listOfNotNull(
        onNewRoom?.let { start ->
            MoreTile(R.string.room_drawer_new, HugeIcons.UserGroup, screen = null) {
                onPicked()
                start()
            }
        },
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(horizontal = 4.dp)) {
        Text(
            text = stringResource(R.string.sidebar_pin_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
        tiles.withIndex().chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { (index, tile) ->
                    val (tint, onTint) = surfaces.iconTint(index)
                    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                    val pinned = tile.screen != null && pinKey(tile.screen) in pins.orEmpty()
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .pressScale(interaction)
                            .clip(MaterialTheme.shapes.large)
                            .background(surfaces.raised)
                            .combinedClickable(
                                interactionSource = interaction,
                                indication = androidx.compose.foundation.LocalIndication.current,
                                role = androidx.compose.ui.semantics.Role.Button,
                                onLongClickLabel = tile.screen?.let {
                                    stringResource(if (pinned) R.string.sidebar_unpin else R.string.sidebar_pin)
                                },
                                onLongClick = tile.screen?.let { screen ->
                                    {
                                        haptics.confirm()
                                        SidebarPins.toggle(context, pinKey(screen))
                                    }
                                },
                                onClick = tile.onClick,
                            )
                            .heightIn(min = 56.dp)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier.size(32.dp).clip(CircleShape).background(tint),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(tile.icon, contentDescription = null, tint = onTint, modifier = Modifier.size(18.dp))
                        }
                        Text(
                            text = stringResource(tile.label),
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (pinned) {
                            Icon(
                                HugeIcons.Pin,
                                contentDescription = stringResource(R.string.sidebar_pinned),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** Opens fully expanded: at the sheet's first height the last entries sat under the nav bar. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SidebarMoreSheet(navController: Navigator, onDismiss: () -> Unit, onNewRoom: (() -> Unit)? = null) {
    AppBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 12.dp)
                .padding(bottom = 12.dp)
                .navigationBarsPadding(),
        ) {
            Text(
                text = stringResource(R.string.drawer_tile_more),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
            SidebarMoreList(navController = navController, onPicked = onDismiss, onNewRoom = onNewRoom)
        }
    }
}
