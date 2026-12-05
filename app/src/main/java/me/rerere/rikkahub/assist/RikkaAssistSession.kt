package me.rerere.rikkahub.assist

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi
import android.service.voice.VoiceInteractionSession
import android.util.Log
import me.rerere.rikkahub.ui.activity.AssistActivity

/**
 * A1 (SOTA round) - one assist session.
 *
 * UI strategy - the AOSP "voice plate" pattern: the session's own content window is
 * disabled ([setUiEnabled] in [onPrepareShow]) and the panel is a regular translucent
 * Activity started through [startAssistantActivity]. That call is what grants the
 * over-keyguard launch and the correct assistant window flags; a plain startActivity would
 * hit background-activity limits instead.
 *
 * Capture: the system delivers the focused activity's AssistStructure / AssistContent via
 * [onHandleAssist] (both API-29+ and legacy 26-28 variants are overridden) and a
 * best-effort screenshot via [onHandleScreenshot]. Everything lands in
 * [AssistContextHolder], which the panel collects.
 */
class RikkaAssistSession(context: Context) : VoiceInteractionSession(context) {

    private var launched = false

    override fun onPrepareShow(args: Bundle?, showFlags: Int) {
        super.onPrepareShow(args, showFlags)
        // We render in our own Activity; no session content window.
        setUiEnabled(false)
        // Clear the previous capture before this show's assist data can arrive (it may
        // land before onShow, and clearing in onShow would then wipe it).
        AssistContextHolder.reset()
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        if (launched) return
        launched = true
        current = this
        closeSystemDialogs()
        launchPanel()
    }

    private fun launchPanel() {
        val intent = Intent(context, AssistActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startAssistantActivity(intent)
        } catch (t: Throwable) {
            // Some OEM builds reject the system-mediated launch path. Fall back to a plain
            // start (works when the app holds SYSTEM_ALERT_WINDOW or the launcher permits a
            // background start); the device checklist pins which path fires per OEM.
            Log.w(TAG, "startAssistantActivity failed, falling back to startActivity", t)
            runCatching { context.startActivity(intent) }
                .onFailure { Log.w(TAG, "assist panel launch failed entirely", it) }
        }
    }

    // API 29+ path. Docs: called once per visible activity; isFocused() marks the one the
    // user is actually looking at. The framework annotates the parameter @NonNull. This
    // override only exists on API 29+ (never invoked below), hence RequiresApi - it gates
    // the AssistState type and its isFocused member for lint.
    @RequiresApi(Build.VERSION_CODES.Q)
    override fun onHandleAssist(state: VoiceInteractionSession.AssistState) {
        super.onHandleAssist(state)
        if (!state.isFocused) return
        captureStructure(state.assistStructure, state.assistContent)
    }

    // API 26-28 path (the framework deprecated this on 29; it never fires there).
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onHandleAssist(
        data: Bundle?,
        structure: android.app.assist.AssistStructure?,
        content: android.app.assist.AssistContent?,
    ) {
        super.onHandleAssist(data, structure, content)
        captureStructure(structure, content)
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        val bmp = screenshot ?: return
        AssistContextHolder.update { prev ->
            (prev ?: AssistContext()).copy(
                screenshot = downscale(bmp),
                capturedAtMs = System.currentTimeMillis(),
            )
        }
        Log.i(TAG, "assist screenshot captured ${bmp.width}x${bmp.height}")
    }

    override fun onHide() {
        super.onHide()
        if (current === this) current = null
        finish()
    }

    private fun captureStructure(
        structure: android.app.assist.AssistStructure?,
        content: android.app.assist.AssistContent?,
    ) {
        val pkg = structure?.activityComponent?.packageName
        val label = pkg?.let {
            runCatching {
                val pm = context.packageManager
                pm.getApplicationInfo(it, 0).loadLabel(pm).toString()
            }.getOrNull()
        }
        val webUri = content?.webUri?.toString()
        val (texts, focused) = structure
            ?.let {
                runCatching { collectScreenText(it) }
                    .onFailure { e -> Log.w(TAG, "assist structure parse failed", e) }
            }
            ?.getOrNull()
            ?: (emptyList<String>() to null)
        AssistContextHolder.update { prev ->
            (prev ?: AssistContext()).copy(
                packageName = pkg ?: prev?.packageName,
                appLabel = label ?: prev?.appLabel,
                webUri = webUri ?: prev?.webUri,
                screenTexts = if (texts.isNotEmpty()) texts else prev?.screenTexts ?: emptyList(),
                focusedText = focused ?: prev?.focusedText,
                capturedAtMs = System.currentTimeMillis(),
            )
        }
        Log.i(TAG, "assist structure captured: pkg=$pkg texts=${texts.size} focused=${focused != null}")
    }

    companion object {
        private const val TAG = "AxonAssist"
        private const val MAX_SCREENSHOT_EDGE = 1024

        @Volatile
        private var current: RikkaAssistSession? = null

        /** Ends the shown session (the panel closed), so the next show creates a fresh one. */
        fun hideCurrent() {
            current?.hide()
        }

        /** Downscale immediately - never retain a full-res display bitmap in memory. */
        private fun downscale(source: Bitmap): Bitmap {
            val maxEdge = maxOf(source.width, source.height)
            if (maxEdge <= MAX_SCREENSHOT_EDGE) return source
            val scale = MAX_SCREENSHOT_EDGE.toFloat() / maxEdge
            return Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        }
    }
}
