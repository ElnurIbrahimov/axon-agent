package me.rerere.rikkahub.ui.components.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.appSurfaces

/** A yes/no question: a serif title on the card colour, a terracotta (or red) confirm, a quiet dismiss. */
@Composable
fun AppConfirmDialog(
    show: Boolean,
    title: String,
    confirmText: String,
    dismissText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
    text: @Composable () -> Unit,
) {
    if (!show) {
        return
    }
    val haptics = rememberAppHaptics()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.headlineSmall) },
        text = text,
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.appSurfaces.card,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        tonalElevation = 0.dp,
        confirmButton = {
            if (destructive) {
                AppDangerButton(onClick = {
                    haptics.longPress()
                    onConfirm()
                }) { Text(confirmText) }
            } else {
                AppPrimaryButton(onClick = onConfirm) { Text(confirmText) }
            }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) { Text(dismissText) }
        },
    )
}
