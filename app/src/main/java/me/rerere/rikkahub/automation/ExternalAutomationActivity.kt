package me.rerere.rikkahub.automation

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.rikkahub.EXTRA_QUICK_ASK_PREFILL
import me.rerere.rikkahub.ui.activity.QuickAskActivity
import org.koin.android.ext.android.inject

/**
 * Exported activity that accepts external automation intents.
 *
 *  * `me.rerere.rikkahub.RUN_TASK` — fire-and-forget headless run. Activity finishes
 *    immediately after handing off to the dispatcher; the dispatcher runs the generation
 *    on the app scope and posts callback broadcasts to the caller's `return_action` /
 *    `return_package` if those extras were provided.
 *  * `me.rerere.rikkahub.RUN_CHAT` — interactive open-the-chat. Reserved; returns
 *    `rejected:not_implemented` in v1 because the UI route to pre-fill the chat input bar
 *    isn't wired yet. Spec marks this as a v1-deferred path.
 *
 * Trust gate is enforced here in the Activity surface ([classifyTrust]): a call runs only
 * when it comes from a verified trusted package or carries the owner's `token` extra.
 * Tasker and MacroDroid launch with a plain startActivity and don't share their identity,
 * so in practice they use the token (copied from the assistant's Local tools page). There is
 * no per-call approval dialog: anything else is rejected.
 *
 * The Activity uses `Theme.Translucent.NoTitleBar` so it never paints a window before
 * `finish()` — important for the autonomous-fire UX (Tasker hands off → no flash).
 */
class ExternalAutomationActivity : Activity() {

    private val config: ExternalAutomationConfig by inject()
    private val dispatcher: ExternalAutomationDispatcher by inject()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val intent = intent ?: run { finish(); return }
        val callerPkg = verifiedCallerPackage()
        val action = intent.action
        // The first extra read unparcels the whole Bundle; a malformed one is dropped here, before
        // the enabled/trust check, instead of crashing the app on the main thread.
        val extras = readExtrasSafely {
            Triple(
                intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_REQUEST_ID),
                intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_RETURN_ACTION),
                intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_RETURN_PACKAGE),
            )
        } ?: run {
            Log.w(TAG, "unreadable intent extras; ignoring the request")
            finish()
            return
        }
        val (requestId, returnAction, returnPackage) = extras
        // Read after the bundle has been unparcelled above, so this cannot throw.
        val presentedToken = intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_TOKEN)

        // Run the trust + dispatch on a coroutine — the Activity itself can finish() right
        // after queuing the work. The dispatcher uses appScope so the run survives
        // Activity teardown.
        CoroutineScope(Dispatchers.Default).launch {
            try {
                handleAction(action, intent, callerPkg, presentedToken, requestId, returnAction, returnPackage)
            } catch (t: Throwable) {
                Log.w(TAG, "external automation activity dispatch failed", t)
            } finally {
                runOnUiThread { finish() }
            }
        }
    }

    /**
     * Binder-verified caller identity only. `callingPackage` is non-null solely for
     * startActivityForResult callers; `getLaunchedFromPackage()` (API 34+) also covers the
     * plain startActivity path. `Activity.getReferrer()` must never feed the trust gate:
     * it is caller-supplied via Intent.EXTRA_REFERRER and trivially spoofable, which would
     * let any installed app impersonate a trusted package. Below API 34, plain-startActivity
     * callers therefore classify as unverified and are rejected; they must use
     * startActivityForResult to be identified.
     */
    private fun verifiedCallerPackage(): String? =
        callingPackage
            ?: if (android.os.Build.VERSION.SDK_INT >= 34) launchedFromPackage else null

    private suspend fun handleAction(
        action: String?,
        intent: android.content.Intent,
        verifiedPkg: String?,
        presentedToken: String?,
        requestId: String?,
        returnAction: String?,
        returnPackage: String?,
    ) {
        // A caller trusted by its token has no verified package; label it for the log and dedup.
        val callerPkg = verifiedPkg ?: if (presentedToken.isNullOrEmpty()) null else TOKEN_CALLER_LABEL
        when (val classification = dispatcher.classifyCaller(verifiedPkg, presentedToken)) {
            is ExternalAutomationDispatcher.TrustResult.Disabled -> {
                dispatcher.rejectAndCallback(callerPkg.orEmpty(), action.orEmpty(), requestId, returnAction, returnPackage, "feature_disabled")
                return
            }
            is ExternalAutomationDispatcher.TrustResult.PendingUserApproval -> {
                // Conservative v1: deny + tell the user via the invocation log. Dialog
                // flow is deferred per the class kdoc.
                dispatcher.rejectAndCallback(callerPkg.orEmpty(), action.orEmpty(), requestId, returnAction, returnPackage, "untrusted_caller")
                return
            }
            is ExternalAutomationDispatcher.TrustResult.Trusted -> { /* proceed */ }
        }

        when (action) {
            ExternalAutomationDispatcher.ACTION_RUN_TASK -> {
                val prompt = ExternalAutomationDispatcher.extractPrompt(
                    intent,
                    ExternalAutomationDispatcher.EXTRA_TASK,
                    ExternalAutomationDispatcher.EXTRA_TASK_B64,
                )
                if (prompt.isNullOrBlank()) {
                    dispatcher.rejectAndCallback(callerPkg.orEmpty(), action, requestId, returnAction, returnPackage, "missing_prompt", callerTrusted = true)
                    return
                }
                dispatcher.dispatchTask(prompt, callerPkg.orEmpty(), requestId, returnAction, returnPackage)
            }
            ExternalAutomationDispatcher.ACTION_RUN_JOB -> {
                val jobId = intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_JOB_ID)
                dispatcher.dispatchJob(jobId, presentedToken, callerPkg.orEmpty(), requestId, returnAction, returnPackage)
            }
            ExternalAutomationDispatcher.ACTION_RUN_CHAT -> {
                // Was a terminal not-implemented rejection while the
                // manifest advertised the action and the dispatcher KDoc claimed it worked.
                // The spec: open the chat with the prompt pre-filled, never auto-send -
                // the quick-ask dialog is exactly that surface.
                val chatPrompt = ExternalAutomationDispatcher.extractPrompt(
                    intent,
                    ExternalAutomationDispatcher.EXTRA_CHAT,
                    ExternalAutomationDispatcher.EXTRA_CHAT_B64,
                )
                if (chatPrompt.isNullOrBlank()) {
                    dispatcher.rejectAndCallback(callerPkg.orEmpty(), action, requestId, returnAction, returnPackage, "missing_prompt", callerTrusted = true)
                    return
                }
                dispatcher.acceptChatPrefill(callerPkg.orEmpty(), requestId, returnAction, returnPackage)
                startActivity(
                    Intent(this, QuickAskActivity::class.java)
                        .putExtra(EXTRA_QUICK_ASK_PREFILL, chatPrompt),
                )
                finish()
            }
            else -> {
                dispatcher.rejectAndCallback(callerPkg.orEmpty(), action.orEmpty(), requestId, returnAction, returnPackage, "unknown_action", callerTrusted = true)
            }
        }
    }

    companion object {
        private const val TAG = "ExtAutomation"
        private const val TOKEN_CALLER_LABEL = "<token>"
    }
}

/**
 * Reads intent extras without letting a malformed Bundle crash the process. Any installed app can
 * start this activity, and unparcelling a Bundle that carries a class this app does not have
 * throws (BadParcelableException and friends are RuntimeExceptions).
 */
internal inline fun <T> readExtrasSafely(read: () -> T): T? = try {
    read()
} catch (_: RuntimeException) {
    null
}
