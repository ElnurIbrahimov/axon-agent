package me.rerere.rikkahub.ui.components.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.modifier.pressScale
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.ui.theme.SheetShape
import me.rerere.rikkahub.ui.theme.appSurfaces

/** Every bottom sheet: one surface, one rounded top, one small handle. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(),
    sheetGesturesEnabled: Boolean = true,
    dragHandle: (@Composable () -> Unit)? = { AppSheetHandle() },
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        sheetState = sheetState,
        sheetGesturesEnabled = sheetGesturesEnabled,
        shape = SheetShape,
        containerColor = MaterialTheme.appSurfaces.card,
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 0.dp,
        // A lighter dim than the old 60% black, which sat heavy on warm paper.
        scrimColor = Color.Black.copy(alpha = if (me.rerere.rikkahub.ui.theme.LocalDarkMode.current) 0.5f else 0.32f),
        dragHandle = dragHandle,
    ) {
        // The sheet lives in its own window; with 3-button navigation the system darkens the
        // strip behind the buttons, so the sheet looked cut off above the screen edge.
        val view = LocalView.current
        SideEffect {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                (view.parent as? DialogWindowProvider)?.window?.isNavigationBarContrastEnforced = false
            }
        }
        content()
    }
}

@Composable
fun AppSheetHandle() {
    Box(
        modifier = Modifier
            .padding(vertical = 10.dp)
            .size(width = 36.dp, height = 4.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.outlineVariant)
    )
}

/**
 * A sheet action row: 20dp icon, label, rounded press highlight; [destructive] draws it in the
 * error colour. A non-null [selected] makes the row one choice of several: it reads as a radio
 * button, and the current choice carries a tick.
 */
@Composable
fun AppSheetItem(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    destructive: Boolean = false,
    selected: Boolean? = null,
) {
    val colors = MaterialTheme.colorScheme
    val itemInteraction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .pressScale(itemInteraction)
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .then(
                if (selected == null) {
                    Modifier.clickable(interactionSource = itemInteraction, indication = LocalIndication.current, onClick = onClick)
                } else {
                    Modifier.selectable(
                        selected = selected,
                        interactionSource = itemInteraction,
                        indication = LocalIndication.current,
                        role = Role.RadioButton,
                        onClick = onClick,
                    )
                }
            )
            .heightIn(min = 52.dp)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (destructive) colors.error else colors.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = if (destructive) colors.error else colors.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (selected == true) {
            Icon(
                imageVector = HugeIcons.Tick01,
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
