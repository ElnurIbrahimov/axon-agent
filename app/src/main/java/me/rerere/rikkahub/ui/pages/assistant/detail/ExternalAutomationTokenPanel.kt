package me.rerere.rikkahub.ui.pages.assistant.detail

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R

/** The caller token Tasker / MacroDroid pass as the `token` extra: tail only, copy, create or replace. */
@Composable
internal fun ExternalAutomationTokenPanel(
    token: String?,
    onCopy: (String) -> Unit,
    onRegenerate: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.external_automation_token_desc), style = MaterialTheme.typography.bodySmall)
        Text(
            text = if (token == null) stringResource(R.string.external_automation_token_none) else maskedToken(token),
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (token != null) {
                AppQuietButton(onClick = { onCopy(token) }) {
                    Text(stringResource(R.string.external_automation_token_copy))
                }
            }
            AppQuietButton(onClick = onRegenerate) {
                Text(
                    stringResource(
                        if (token == null) R.string.external_automation_token_create else R.string.external_automation_token_new,
                    ),
                )
            }
        }
    }
}

/** Only the last four characters, so a screenshot or screen recording doesn't carry the token. */
internal fun maskedToken(token: String): String = "••••••••" + token.takeLast(4)

/** Copies [text] marked sensitive, so Android 13+ keeps it out of the clipboard preview. */
internal fun copySensitive(context: Context, label: String, text: String) {
    val clip = ClipData.newPlainText(label, text)
    if (Build.VERSION.SDK_INT >= 33) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}
