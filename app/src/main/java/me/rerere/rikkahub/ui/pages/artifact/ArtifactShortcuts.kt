package me.rerere.rikkahub.ui.pages.artifact

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.repository.ArtifactRepository
import me.rerere.rikkahub.ui.components.message.tools.ARTIFACT_MAX_PREVIEW_CHARS
import me.rerere.rikkahub.ui.components.message.tools.artifactPreviewHtml
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.webview.webViewOriginHost
import org.koin.android.ext.android.inject
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * U5 - a saved artifact on the home screen: one tap opens its newest version full screen. The
 * shortcut starts [ArtifactShortcutActivity], which is not exported (only the system, starting the
 * shortcut Axon pinned, can open it); that hands the page to the app with a one-time token.
 */
object ArtifactShortcuts {
    const val EXTRA_ARTIFACT_ID = "artifact_id"
    private const val ID_PREFIX = "artifact-"
    private const val SHORT_LABEL_MAX = 24
    private const val LONG_LABEL_MAX = 60

    internal fun shortcutId(artifactId: String): String = ID_PREFIX + artifactId

    fun supported(context: Context): Boolean = ShortcutManagerCompat.isRequestPinShortcutSupported(context)

    /** Asks the launcher to pin [title] (it shows its own confirmation); false when it cannot. */
    fun pin(context: Context, artifactId: String, title: String): Boolean {
        if (!supported(context)) return false
        val label = title.ifBlank { context.getString(R.string.artifact_untitled) }
        val intent = Intent(context, ArtifactShortcutActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .putExtra(EXTRA_ARTIFACT_ID, artifactId)
        val info = ShortcutInfoCompat.Builder(context, shortcutId(artifactId))
            .setShortLabel(label.take(SHORT_LABEL_MAX))
            .setLongLabel(label.take(LONG_LABEL_MAX))
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(intent)
            .build()
        return runCatching { ShortcutManagerCompat.requestPinShortcut(context, info, null) }
            .onFailure { Log.w("ArtifactShortcuts", "pin failed for $artifactId", it) }
            .getOrDefault(false)
    }
}

/**
 * One-time tokens for pages Axon itself asked the main activity to open. The main activity is
 * exported; a token only exists in this process, so no other app can make it open a page.
 */
object ArtifactLaunch {
    const val ACTION_OPEN_ARTIFACT = "me.rerere.rikkahub.action.OPEN_ARTIFACT"
    const val EXTRA_TOKEN = "artifact_token"
    private val pending = ConcurrentHashMap<String, Screen.WebView>()

    fun offer(screen: Screen.WebView): String = Uuid.random().toString().also { pending[it] = screen }

    /** The page for [token], once; null for an unknown or used token. */
    fun claim(token: String?): Screen.WebView? = token?.let { pending.remove(it) }
}

/** Opens the pinned artifact's newest version, then closes. */
class ArtifactShortcutActivity : ComponentActivity() {
    private val repository: ArtifactRepository by inject()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent?.getStringExtra(ArtifactShortcuts.EXTRA_ARTIFACT_ID)?.takeIf { it.isNotBlank() }
        if (id == null) {
            finish()
            return
        }
        lifecycleScope.launch {
            val newest = runCatching { withContext(Dispatchers.IO) { repository.newestOf(id) } }
                .onFailure { Log.w("ArtifactShortcut", "artifact $id unreadable", it) }
                .getOrNull()
            if (newest == null || newest.content.length > ARTIFACT_MAX_PREVIEW_CHARS) {
                Toast.makeText(this@ArtifactShortcutActivity, R.string.artifact_shortcut_gone, Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            val contentId = withContext(Dispatchers.IO) {
                WebViewContentCache.store(cacheDir, artifactPreviewHtml(newest.kind, newest.content))
            }
            val token = ArtifactLaunch.offer(
                Screen.WebView(contentId = contentId, storageHost = webViewOriginHost(newest.id), artifactId = newest.id),
            )
            startActivity(
                Intent(this@ArtifactShortcutActivity, RouteActivity::class.java)
                    .setAction(ArtifactLaunch.ACTION_OPEN_ARTIFACT)
                    .putExtra(ArtifactLaunch.EXTRA_TOKEN, token)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
            finish()
        }
    }
}
