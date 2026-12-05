package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.AppMotion
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.LocalChatFonts
import me.rerere.rikkahub.ui.theme.UserBubbleShape
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.theme.messageTextStyle
import me.rerere.rikkahub.ui.theme.rememberChatFonts

/**
 * A small chat drawn in the current theme at the top of the appearance pages: the owner's
 * bubble, a reply with a bold word and a bit of code, and the ask box. The reply and the bubble
 * use the chat's real faces and sizes (the reply serif at 18), so the sample is what a chat will
 * look like. Theme changes apply at once; the sample's colours glide rather than jump.
 */
@Composable
internal fun AppearancePreview(modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val surfaces = MaterialTheme.appSurfaces
    val glide = AppMotion.current.slowEffects<androidx.compose.ui.graphics.Color>()
    val page by animateColorAsState(scheme.background, glide, label = "preview-page")
    val bubble by animateColorAsState(surfaces.userBubble, glide, label = "preview-bubble")
    val ink by animateColorAsState(scheme.onSurface, glide, label = "preview-ink")
    val accent by animateColorAsState(scheme.primary, glide, label = "preview-accent")
    val field by animateColorAsState(surfaces.raised, glide, label = "preview-field")
    val code by animateColorAsState(surfaces.codeBlock, glide, label = "preview-code")
    val display = LocalSettings.current.displaySetting
    val fonts = LocalChatFonts.current ?: rememberChatFonts(display)
    val base = LocalTextStyle.current
    val replyStyle = fonts.messageTextStyle(base, isUser = false, fontSizeRatio = display.fontSizeRatio)
    val userStyle = fonts.messageTextStyle(base, isUser = true, fontSizeRatio = display.fontSizeRatio)
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = page,
        border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.5f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(modifier = Modifier.fillMaxWidth()) {
                Spacer(Modifier.weight(1f))
                Surface(shape = UserBubbleShape, color = bubble, contentColor = ink, modifier = Modifier.widthIn(max = 240.dp)) {
                    Text(
                        text = stringResource(R.string.appearance_preview_question),
                        style = userStyle,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                    )
                }
            }
            // One sentence with its bold phrase in a placeholder (edge spaces in resources are trimmed).
            val bold = stringResource(R.string.appearance_preview_answer_bold)
            val sentence = stringResource(R.string.appearance_preview_answer, bold)
            val at = sentence.indexOf(bold)
            Text(
                text = buildAnnotatedString {
                    append(sentence)
                    if (at >= 0) addStyle(SpanStyle(fontWeight = FontWeight.SemiBold), at, at + bold.length)
                },
                style = replyStyle,
                color = ink,
            )
            Text(
                text = "cron: 0 7 * * 1-5",
                fontFamily = JetbrainsMono,
                style = MaterialTheme.typography.bodySmall,
                color = ink,
                modifier = Modifier
                    .clip(MaterialTheme.shapes.small)
                    .background(code)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.large)
                    .background(field)
                    .padding(start = 14.dp, end = 5.dp, top = 5.dp, bottom = 5.dp),
            ) {
                Text(
                    text = stringResource(R.string.appearance_preview_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ink.copy(alpha = 0.5f),
                    modifier = Modifier.weight(1f),
                )
                Box(Modifier.size(30.dp).clip(CircleShape).background(accent))
            }
        }
    }
}
