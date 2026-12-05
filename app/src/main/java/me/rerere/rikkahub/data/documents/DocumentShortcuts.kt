package me.rerere.rikkahub.data.documents

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * [markdown] made into a PDF by the document engine (its print theme, KaTeX, tables, Mermaid; no
 * network) and saved as a new file in Documents/Axon named after [name].
 */
suspend fun saveMarkdownAsPdf(context: Context, renderer: DocumentRenderer, name: String, markdown: String): SavedDocument {
    val title = DocOutput.sanitizeBaseName(name, DocFormat.PDF)
    val spec = buildJsonObject {
        put("kind", "pdf")
        put("title", title)
        put("markdown", markdown)
        put("theme", "clean")
        put("images", JsonObject(emptyMap()))
    }
    val bytes = renderer.render(DocFormat.PDF, spec.toString(), title)
    return withContext(Dispatchers.IO) { DocOutput.save(context, name, DocFormat.PDF, bytes) }
}

/** Opens a saved document in the app he has for its type; false when there is none. */
fun openSavedDocument(context: Context, saved: SavedDocument): Boolean {
    val parsed = saved.uri.toUri()
    val uri = if (parsed.scheme == "file") {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(parsed.path ?: saved.path))
    } else {
        parsed
    }
    val view = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, saved.mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(view)
        true
    } catch (e: ActivityNotFoundException) {
        Log.w("DocumentShortcuts", "no app opens ${saved.mime}", e)
        false
    }
}
