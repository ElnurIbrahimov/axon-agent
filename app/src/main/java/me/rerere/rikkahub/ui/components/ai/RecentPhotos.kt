package me.rerere.rikkahub.ui.components.ai

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.getActivity

/** How many of his newest photos the "+" sheet shows. */
internal const val RECENT_PHOTO_COUNT = 20

/** The most photos one strip pick attaches at once. */
internal const val MAX_STRIP_PICKS = 10

// As strings, not Manifest constants: the API 33/34 names are only read on the versions that have them.
private const val READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"
private const val READ_MEDIA_VISUAL_USER_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
private const val READ_EXTERNAL_STORAGE = "android.permission.READ_EXTERNAL_STORAGE"

/** What the strip may show: all his photos, only the ones he chose for the app (Android 14+), or none yet. */
internal enum class PhotoAccess { FULL, PARTIAL, NONE }

/** What the strip asks for on Android [sdk]: on 14+ both, so the system offers "Select photos" too. */
internal fun recentPhotoPermissions(sdk: Int): List<String> = when {
    sdk >= 34 -> listOf(READ_MEDIA_IMAGES, READ_MEDIA_VISUAL_USER_SELECTED)
    sdk >= 33 -> listOf(READ_MEDIA_IMAGES)
    else -> listOf(READ_EXTERNAL_STORAGE)
}

/** The access the strip has on Android [sdk], from what is [granted]. */
internal fun photoAccess(sdk: Int, granted: (String) -> Boolean): PhotoAccess = when {
    sdk >= 33 && granted(READ_MEDIA_IMAGES) -> PhotoAccess.FULL
    sdk >= 34 && granted(READ_MEDIA_VISUAL_USER_SELECTED) -> PhotoAccess.PARTIAL
    sdk < 33 && granted(READ_EXTERNAL_STORAGE) -> PhotoAccess.FULL
    else -> PhotoAccess.NONE
}

/** [item] picked or unpicked; a pick past [max] is ignored. Picks keep their order (the badge numbers). */
internal fun <T> togglePick(picked: List<T>, item: T, max: Int = MAX_STRIP_PICKS): List<T> = when {
    item in picked -> picked - item
    picked.size >= max -> picked
    else -> picked + item
}

/** His [limit] newest photos, newest first, read off the main thread; empty when they cannot be read. */
internal suspend fun queryRecentPhotos(context: Context, limit: Int = RECENT_PHOTO_COUNT): List<Uri> =
    withContext(Dispatchers.IO) {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val args = Bundle().apply {
            putString(android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "${MediaStore.Images.Media.DATE_ADDED} DESC")
            putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, limit)
        }
        try {
            context.contentResolver.query(collection, arrayOf(MediaStore.Images.Media._ID), args, null)?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val uris = ArrayList<Uri>(limit)
                while (uris.size < limit && cursor.moveToNext()) {
                    uris += ContentUris.withAppendedId(collection, cursor.getLong(idColumn))
                }
                uris
            } ?: emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // A revoked grant or a provider that refuses the query: the strip shows no photos.
            Log.w(TAG, "recent photos not readable", e)
            emptyList()
        }
    }

private fun granted(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private const val TAG = "RecentPhotos"

private val TileSize = 76.dp
private val TileShape = RoundedCornerShape(14.dp)

/**
 * The top of the "+" sheet: a camera tile, then his newest photos. Tapping photos picks them
 * (numbered badges, several at once) and "Add N photos" attaches them. Without access it asks in
 * one tile; once refused for good, the tile opens the app's settings. With only some photos
 * shared (Android 14+), a last tile lets him share more.
 */
@Composable
internal fun RecentPhotosStrip(
    onAttach: (List<Uri>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val sdk = Build.VERSION.SDK_INT
    val reducedMotion = rememberReducedMotion()
    val haptics = rememberAppHaptics()
    var access by remember { mutableStateOf(photoAccess(sdk) { granted(context, it) }) }
    var asked by rememberSaveable { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var photos by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var picked by remember { mutableStateOf<List<Uri>>(emptyList()) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        asked = true
        access = photoAccess(sdk) { permission -> granted(context, permission) }
        reload++
    }
    // Back from the app's settings or the system's photo choice: the access may have changed.
    LifecycleResumeEffect(context) {
        access = photoAccess(sdk) { permission -> granted(context, permission) }
        reload++
        onPauseOrDispose { }
    }
    LaunchedEffect(access, reload) {
        photos = if (access == PhotoAccess.NONE) emptyList() else queryRecentPhotos(context)
        picked = picked.filter { it in photos }
    }
    val lastPickCount = remember { mutableIntStateOf(1) }
    LaunchedEffect(picked.size) {
        if (picked.isNotEmpty()) lastPickCount.intValue = picked.size
    }
    val askForPhotos: () -> Unit = {
        val activity = context.getActivity()
        val refusedForGood = asked && activity != null && access == PhotoAccess.NONE &&
            recentPhotoPermissions(sdk).none { activity.shouldShowRequestPermissionRationale(it) }
        if (refusedForGood) {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } else {
            permissionLauncher.launch(recentPhotoPermissions(sdk).toTypedArray())
        }
    }

    if (access == PhotoAccess.NONE) {
        // No access yet: one quiet full-width line, not an odd-sized tile beside the others.
        Row(
            modifier = modifier
                .fillMaxWidth()
                .clip(TileShape)
                .clickable(onClick = askForPhotos, role = Role.Button)
                .padding(horizontal = 4.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                HugeIcons.Image02,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.recent_photos_allow),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Icon(
                HugeIcons.ArrowRight01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    if (photos.isEmpty() && access == PhotoAccess.FULL) return
    Column(modifier = modifier.fillMaxWidth()) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(photos, key = { it.toString() }) { uri ->
                val order = picked.indexOf(uri)
                PhotoTile(
                    uri = uri,
                    order = order.takeIf { it >= 0 }?.plus(1),
                    reducedMotion = reducedMotion,
                    onClick = {
                        haptics.tick()
                        picked = togglePick(picked, uri)
                    },
                )
            }
            if (access == PhotoAccess.PARTIAL) {
                item(key = "more") {
                    StripTile(
                        icon = HugeIcons.Add01,
                        label = stringResource(R.string.recent_photos_more),
                        onClick = askForPhotos,
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = picked.isNotEmpty(),
            enter = if (reducedMotion) EnterTransition.None else expandVertically(tween(180)) + fadeIn(tween(180)),
            exit = if (reducedMotion) ExitTransition.None else shrinkVertically(tween(140)) + fadeOut(tween(120)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                AppPrimaryButton(
                    onClick = {
                        val chosen = picked
                        picked = emptyList()
                        onAttach(chosen)
                    },
                ) {
                    // The count of the last pick stays while the button folds away.
                    val count = if (picked.isNotEmpty()) picked.size else lastPickCount.intValue
                    Text(pluralStringResource(R.plurals.recent_photos_add, count, count))
                }
            }
        }
    }
}

/** A raised square (or a double-wide one) with an icon and a word: the camera, the ask, "more photos". */
@Composable
private fun StripTile(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    wide: Boolean = false,
) {
    Column(
        modifier = modifier
            .height(TileSize)
            .width(if (wide) TileSize * 2 else TileSize)
            .clip(TileShape)
            .background(MaterialTheme.appSurfaces.raised)
            .clickable(onClick = onClick, role = Role.Button)
            .padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurface)
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** One recent photo; [order] is its pick number (1, 2, ...) or null when not picked. */
@Composable
private fun PhotoTile(
    uri: Uri,
    order: Int?,
    reducedMotion: Boolean,
    onClick: () -> Unit,
) {
    val chosen = order != null
    val inset by animateFloatAsState(
        targetValue = if (chosen) 0.9f else 1f,
        animationSpec = if (reducedMotion) snap() else tween(160),
        label = "photoPick",
    )
    val description = stringResource(R.string.recent_photo)
    Box(
        modifier = Modifier
            .size(TileSize)
            .semantics {
                contentDescription = description
                selected = chosen
                role = Role.Checkbox
            }
            .clip(TileShape)
            .background(MaterialTheme.appSurfaces.raised)
            .clickable(onClick = onClick),
    ) {
        AsyncImage(
            model = uri,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = inset
                    scaleY = inset
                }
                .clip(TileShape)
                .then(
                    if (chosen) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, TileShape) else Modifier,
                ),
        )
        if (order != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
                    .border(1.5.dp, MaterialTheme.colorScheme.onPrimary, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = order.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            }
        }
    }
}
