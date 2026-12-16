package me.rerere.rikkahub.ui.activity

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import me.rerere.rikkahub.QuickActionHandoff
import me.rerere.rikkahub.RouteActivity

class GeminiOAuthRedirectActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(
            Intent(this, RouteActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(RouteActivity.EXTRA_OPEN_GEMINI_SETTINGS, true)
                // Proves this start is ours where the router cannot see who sent it (Android 8-14).
                putExtra(QuickActionHandoff.EXTRA_NONCE, QuickActionHandoff.arm(QuickActionHandoff.PROVIDER_SETTINGS))
            }
        )
        finish()
    }
}
