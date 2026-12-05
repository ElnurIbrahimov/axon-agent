package me.rerere.rikkahub.data.ai.media

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File

/**
 * Gets a finished video or song out of the app: a copy in the phone's own gallery (Movies or
 * Music), a share sheet, or a player opened on the file itself (through the app's FileProvider,
 * which serves filesDir).
 */
internal object MediaExport {

    /** Where in his shared storage a saved copy goes. */
    enum class Shelf(val publicDir: String) {
        MOVIES(Environment.DIRECTORY_MOVIES),
        MUSIC(Environment.DIRECTORY_MUSIC),
    }

    private const val SUBFOLDER = "Axon"

    /**
     * Saves a copy of [file] in [shelf] (Movies/Axon or Music/Axon) and returns its gallery uri.
     * From Android 10 through MediaStore: a pending row, the bytes, then the row made visible; a
     * failed copy removes its row. Before that, the public folder and a media scan.
     */
    fun saveToGallery(context: Context, file: File, mimeType: String, shelf: Shelf): Uri {
        require(file.isFile && file.length() > 0) { "Nothing to save: ${file.name} is missing or empty" }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val collection = when (shelf) {
                Shelf.MOVIES -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                Shelf.MUSIC -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${shelf.publicDir}/$SUBFOLDER")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: error("The gallery refused ${file.name}")
            try {
                val out = resolver.openOutputStream(uri) ?: error("The gallery gave no place to write ${file.name}")
                out.use { sink -> file.inputStream().use { it.copyTo(sink) } }
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            return uri
        }
        @Suppress("DEPRECATION") // The public folder is the only way before Android 10.
        val dir = File(Environment.getExternalStoragePublicDirectory(shelf.publicDir), SUBFOLDER).apply { mkdirs() }
        val target = File(dir, file.name)
        file.copyTo(target, overwrite = true)
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mimeType), null)
        return Uri.fromFile(target)
    }

    /**
     * [file] as a content uri other apps may read. A var so a JVM test on Windows can stand in for
     * FileProvider, whose root check assumes '/' separators.
     */
    internal var contentUri: (Context, File) -> Uri = { context, file ->
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    /** Opens [file] itself in whatever player the phone offers. */
    fun viewIntent(context: Context, file: File, mimeType: String): Intent =
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(contentUri(context, file), mimeType)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    /** The share sheet for [file], sent as the file itself. */
    fun shareIntent(context: Context, file: File, mimeType: String): Intent =
        Intent.createChooser(
            Intent(Intent.ACTION_SEND)
                .setType(mimeType)
                .putExtra(Intent.EXTRA_STREAM, contentUri(context, file))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            null,
        )
}
