package me.rerere.rikkahub.ui.components.message

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Share08
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.documents.MadeFile
import me.rerere.rikkahub.data.documents.madeFileOnDisk
import me.rerere.rikkahub.data.documents.madeFilesOf
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.theme.appSurfaces
import java.io.File
import java.io.IOException

/**
 * The files Axon made in this reply (make_document / make_slides / make_spreadsheet, and
 * write_text_file / zip_files saved in Documents/Axon) as chips; a tap offers Open, Share and Save.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MadeFilesList(parts: List<UIMessagePart>) {
    val made = remember(parts) { madeFilesOf(parts) }
    if (made.isEmpty()) return

    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<MadeFile?>(null) }
    var saving by remember { mutableStateOf<MadeFile?>(null) }

    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { target ->
        val file = saving.also { saving = null } ?: return@rememberLauncherForActivityResult
        if (target == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                try {
                    val local = madeFileOnDisk(file.path) ?: return@withContext false
                    val out = context.contentResolver.openOutputStream(target) ?: return@withContext false
                    out.use { o -> local.inputStream().use { it.copyTo(o) } }
                    true
                } catch (e: IOException) {
                    android.util.Log.w("MadeFiles", "saving a copy failed", e)
                    false
                } catch (e: SecurityException) {
                    android.util.Log.w("MadeFiles", "saving a copy was refused", e)
                    false
                }
            }
            if (!saved) Toast.makeText(context, resources.getString(R.string.made_file_unreadable), Toast.LENGTH_SHORT).show()
        }
    }

    /** The file's content URI, only when it really is in Documents/Axon or Pictures/Axon and exists. */
    fun uriOf(file: MadeFile): Uri? {
        val local = madeFileOnDisk(file.path)
        if (local == null) {
            Toast.makeText(context, resources.getString(R.string.made_file_unreadable), Toast.LENGTH_SHORT).show()
            return null
        }
        return try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", local)
        } catch (e: IllegalArgumentException) {
            android.util.Log.w("MadeFiles", "no FileProvider root for ${file.name}", e)
            null
        }
    }

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        made.forEach { file ->
            Surface(
                onClick = { selected = file },
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(imageVector = HugeIcons.File02, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(
                        text = file.name,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 220.dp),
                    )
                }
            }
        }
    }

    val file = selected ?: return
    AppBottomSheet(
        onDismissRequest = { selected = null },
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(text = file.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            MadeFileAction(HugeIcons.File02, resources.getString(R.string.made_file_open)) {
                selected = null
                val uri = uriOf(file) ?: return@MadeFileAction
                val view = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, file.mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try {
                    context.startActivity(view)
                } catch (e: ActivityNotFoundException) {
                    android.util.Log.w("MadeFiles", "no app opens ${file.mime}", e)
                    Toast.makeText(context, resources.getString(R.string.made_file_no_app), Toast.LENGTH_SHORT).show()
                }
            }
            MadeFileAction(HugeIcons.Share08, resources.getString(R.string.common_share)) {
                selected = null
                val uri = uriOf(file) ?: return@MadeFileAction
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = file.mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri(file.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, null))
            }
            MadeFileAction(HugeIcons.FileImport, resources.getString(R.string.common_save)) {
                selected = null
                saving = file
                saveLauncher.launch(file.name)
            }
        }
    }
}

@Composable
private fun MadeFileAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    // Flat raised tiles: the sheet is already the card colour.
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.appSurfaces.raised,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .padding(16.dp)
                .fillMaxWidth(),
        ) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.padding(4.dp))
            Text(text = label, style = MaterialTheme.typography.titleMedium)
        }
    }
}
