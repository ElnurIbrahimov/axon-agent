package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.appSurfaces
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider

enum class TagType {
    DEFAULT,
    SUCCESS,
    ERROR,
    WARNING,
    INFO
}

@Composable
fun Tag(
    modifier: Modifier = Modifier,
    type: TagType = TagType.DEFAULT,
    onClick: (() -> Unit)? = null,
    children: @Composable RowScope.() -> Unit
) {
    // The theme's own quiet colours: the fixed candy pastels (light blue, bright green) clashed
    // with the warm palette in both modes, and an icon inside never got the text colour, so the
    // modality arrows read white-on-mint.
    val surfaces = MaterialTheme.appSurfaces
    val colors = MaterialTheme.colorScheme
    val background = when (type) {
        TagType.SUCCESS -> surfaces.accentContainer
        TagType.ERROR -> colors.errorContainer
        TagType.WARNING -> colors.tertiaryContainer
        TagType.INFO, TagType.DEFAULT -> surfaces.raised
    }
    val textColor = when (type) {
        TagType.SUCCESS -> surfaces.onAccentContainer
        TagType.ERROR -> colors.onErrorContainer
        TagType.WARNING -> colors.onTertiaryContainer
        TagType.INFO, TagType.DEFAULT -> colors.onSurfaceVariant
    }
    CompositionLocalProvider(LocalContentColor provides textColor) {
    ProvideTextStyle(MaterialTheme.typography.labelSmall.copy(color = textColor)) {
        Row(
            modifier = modifier
                .clip(RoundedCornerShape(50))
                .background(background)
                .let {
                    if (onClick != null) {
                        it.clickable { onClick() }
                    } else {
                        it
                    }
                }
                .padding(horizontal = 6.dp, vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            children()
        }
    }
    }
}

@Composable
@Preview(showBackground = true)
private fun TagPreview() {
    Column(
        modifier = Modifier.padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Tag(type = TagType.SUCCESS) {
            Text("测试")
        }
        Tag(type = TagType.ERROR) {
            Text("测试")
        }
        Tag(type = TagType.WARNING) {
            Text("测试")
        }
        Tag(type = TagType.INFO) {
            Text("测试")
        }
        Tag(type = TagType.DEFAULT) {
            Text("测试")
        }
    }
}
