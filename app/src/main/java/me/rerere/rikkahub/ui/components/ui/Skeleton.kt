package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * Grey rows in the shape of the list that is loading, with a soft shimmer: the page keeps its
 * layout instead of a spinner in the middle that then jumps to content.
 */
@Composable
fun SkeletonList(modifier: Modifier = Modifier, rows: Int = 6) {
    val loading = stringResource(R.string.loading_list)
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .semantics { contentDescription = loading },
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        repeat(rows) { index ->
            SkeletonRow(widthFraction = SkeletonWidths[index % SkeletonWidths.size])
        }
    }
}

/** Uneven line lengths read as text, not as a grid of bars. */
private val SkeletonWidths = listOf(0.72f, 0.55f, 0.84f, 0.62f, 0.78f, 0.5f)

@Composable
private fun SkeletonRow(widthFraction: Float) {
    val fill = MaterialTheme.appSurfaces.raised
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.appSurfaces.card)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(24.dp).clip(CircleShape).shimmer(isLoading = true).background(fill))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Box(
                Modifier
                    .fillMaxWidth(widthFraction)
                    .height(12.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .shimmer(isLoading = true)
                    .background(fill)
            )
            Box(
                Modifier
                    .fillMaxWidth(widthFraction * 0.6f)
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .shimmer(isLoading = true)
                    .background(fill)
            )
        }
    }
}
