package me.rerere.rikkahub.ui.components.richtext

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.compose.ui.platform.UriHandler
import androidx.core.net.toUri
import me.rerere.rikkahub.R
import me.rerere.rikkahub.utils.openUrl

/**
 * Opens links tapped in replies. Compose's own handler starts an ACTION_VIEW intent and throws when
 * no app takes it, so a relative link ("notes/readme.md") or an unusual scheme in a model's reply
 * crashed the app. Web links open in the in-app browser tab; other schemes go to whichever app
 * handles them; anything that cannot be opened shows a message.
 */
class SafeUriHandler(private val context: Context) : UriHandler {
    override fun openUri(uri: String) {
        val link = uri.trim()
        when (link.toUri().scheme?.lowercase()) {
            "http", "https" -> context.openUrl(link)
            null, "", "file", "content", "javascript", "intent" -> cannotOpen(link)
            else -> try {
                context.startActivity(Intent(Intent.ACTION_VIEW, link.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: ActivityNotFoundException) {
                Log.w("SafeUriHandler", "no app opens $link", e)
                cannotOpen(link)
            } catch (e: SecurityException) {
                Log.w("SafeUriHandler", "not allowed to open $link", e)
                cannotOpen(link)
            }
        }
    }

    private fun cannotOpen(link: String) {
        Toast.makeText(context, context.getString(R.string.link_cannot_open, link.take(80)), Toast.LENGTH_SHORT).show()
    }
}
