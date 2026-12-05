package me.rerere.rikkahub.ui.utils

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File

/**
 * Brief round - open a sandbox file in whatever external app can handle it (share
 * sheet when several match). Returns false when the file is missing or no activity
 * exists; never throws. The FileProvider authority follows the manifest convention
 * `${applicationId}.fileprovider`.
 */
fun openFileExternally(context: Context, path: String): Boolean {
    val file = File(path)
    if (!file.isFile) return false
    return try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}
