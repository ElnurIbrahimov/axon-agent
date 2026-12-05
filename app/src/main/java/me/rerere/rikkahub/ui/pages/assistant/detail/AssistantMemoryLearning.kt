package me.rerere.rikkahub.ui.pages.assistant.detail

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.phone.PlaceVisits
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.hasUsageStatsPermission

private const val TAG = "AssistantMemoryLearning"

/** A place name's length cap in the rename field. */
private const val PLACE_NAME_MAX = 60

/**
 * Memory plan Batch 2 - what Axon learns from his days: learn from what he does, the daily
 * self-check, using what it learned in every reply (Batch 4), the two day logs (each behind its
 * permission), the Places list and the "How well Axon knows you" page. A log switch turns on
 * only once its permission is granted.
 */
@Composable
internal fun MemoryLearningSection(settings: Settings, vm: AssistantDetailVM) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val nav = LocalNavController.current
    var showPlaces by remember { mutableStateOf(false) }

    // Usage access is a special permission: its settings page, then a check on the way back.
    val usageAccessLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.hasUsageStatsPermission()) {
            vm.setMemoryUsageSummary(true)
        } else {
            toaster.show(resources.getString(R.string.memory_usage_access_off))
        }
    }

    fun placesOn() {
        vm.setMemoryPlacesVisited(true, context)
    }

    fun placesStayOff() {
        toaster.show(resources.getString(R.string.memory_places_background_off))
    }

    // Android 11+ grants "Allow all the time" only on the app's own settings page.
    val appSettingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (hasBackgroundLocation(context)) placesOn() else placesStayOff()
    }
    val backgroundLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) placesOn() else placesStayOff()
    }

    fun askBackground() {
        when {
            hasBackgroundLocation(context) -> placesOn()
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                toaster.show(resources.getString(R.string.memory_places_background_hint))
                val intent = Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    "package:${context.packageName}".toUri(),
                )
                try {
                    appSettingsLauncher.launch(intent)
                } catch (e: ActivityNotFoundException) {
                    Log.w(TAG, "no app settings page to grant background location", e)
                    placesStayOff()
                }
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                backgroundLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)

            else -> placesOn()
        }
    }

    val locationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        if (results[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
            askBackground()
        } else {
            toaster.show(resources.getString(R.string.memory_places_location_off))
        }
    }

    fun turnPlacesOn() {
        if (hasFineLocation(context)) {
            askBackground()
        } else {
            locationLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }

    fun turnUsageOn() {
        if (context.hasUsageStatsPermission()) {
            vm.setMemoryUsageSummary(true)
            return
        }
        try {
            usageAccessLauncher.launch(Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS))
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "no Usage access settings page", e)
            toaster.show(resources.getString(R.string.memory_usage_access_off))
        }
    }

    AppCardGroup {
        row(
            title = R.string.assistant_page_memory_say_do,
            subtitle = R.string.assistant_page_memory_say_do_desc,
            checked = settings.memorySayDo,
            onCheckedChange = { vm.setMemorySayDo(it) },
        )
        row(
            title = R.string.assistant_page_memory_surprise_loop,
            subtitle = R.string.assistant_page_memory_surprise_loop_desc,
            checked = settings.memorySurpriseLoop,
            onCheckedChange = { vm.setMemorySurpriseLoop(it) },
        )
        row(
            title = R.string.assistant_page_memory_self_model,
            subtitle = R.string.assistant_page_memory_self_model_desc,
            checked = settings.memorySelfModel,
            onCheckedChange = { vm.setMemorySelfModel(it) },
        )
        row(
            title = R.string.assistant_page_memory_usage_summary,
            subtitle = R.string.assistant_page_memory_usage_summary_desc,
            checked = settings.memoryUsageSummary,
            onCheckedChange = { on -> if (on) turnUsageOn() else vm.setMemoryUsageSummary(false) },
        )
        row(
            title = R.string.assistant_page_memory_places,
            subtitle = R.string.assistant_page_memory_places_desc,
            checked = settings.memoryPlacesVisited,
            onCheckedChange = { on -> if (on) turnPlacesOn() else vm.setMemoryPlacesVisited(false, context) },
        )
        row(
            title = R.string.memory_places_title,
            subtitle = R.string.assistant_page_memory_places_list_desc,
            onClick = {
                vm.loadKnownPlaces()
                showPlaces = true
            },
        )
        row(
            title = R.string.knows_title,
            subtitle = R.string.assistant_page_memory_knows_you_desc,
            onClick = { nav.navigate(Screen.KnowsYou) },
        )
    }

    if (showPlaces) {
        val places by vm.knownPlaces.collectAsStateWithLifecycle()
        PlacesSheet(
            places = places,
            onRename = vm::renameKnownPlace,
            onForget = vm::forgetKnownPlace,
            onDismiss = { showPlaces = false },
        )
    }
}

/** The places Axon knows: his name, the looked-up one or "Place near…"; visits; Rename and Forget (asked first). */
@Composable
private fun PlacesSheet(
    places: List<KnownPlaceEntity>,
    onRename: (String, String) -> Unit,
    onForget: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var renaming by remember { mutableStateOf<KnownPlaceEntity?>(null) }
    var draft by remember { mutableStateOf("") }
    var forgetting by remember { mutableStateOf<KnownPlaceEntity?>(null) }

    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.memory_places_title), style = MaterialTheme.typography.titleMedium)
            if (places.isEmpty()) {
                Text(
                    text = stringResource(R.string.memory_places_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            places.forEach { place ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = PlaceVisits.labelOf(place),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = pluralStringResource(R.plurals.memory_places_visits, place.visits, place.visits),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    AppQuietButton(onClick = {
                        draft = place.label.orEmpty()
                        renaming = place
                    }) { Text(stringResource(R.string.memory_places_rename)) }
                    AppQuietButton(onClick = { forgetting = place }) { Text(stringResource(R.string.memory_places_forget)) }
                }
            }
        }
    }

    AppConfirmDialog(
        show = renaming != null,
        title = stringResource(R.string.memory_places_rename_title),
        confirmText = stringResource(R.string.assistant_page_save),
        dismissText = stringResource(R.string.assistant_page_cancel),
        onConfirm = {
            renaming?.let { onRename(it.placeKey, draft) }
            renaming = null
        },
        onDismiss = { renaming = null },
    ) {
        AppTextField(
            value = draft,
            onValueChange = { draft = it.take(PLACE_NAME_MAX) },
            labelText = stringResource(R.string.memory_places_name_label),
            singleLine = true,
        )
    }

    AppConfirmDialog(
        show = forgetting != null,
        title = stringResource(R.string.memory_places_forget_title),
        confirmText = stringResource(R.string.memory_places_forget),
        dismissText = stringResource(R.string.assistant_page_cancel),
        onConfirm = {
            forgetting?.let { onForget(it.placeKey) }
            forgetting = null
        },
        onDismiss = { forgetting = null },
        destructive = true,
    ) {
        Text(stringResource(R.string.memory_places_forget_text))
    }
}

private fun hasFineLocation(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

/** Background location; below Android 10 fine location already covers it. */
private fun hasBackgroundLocation(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
    return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
}
