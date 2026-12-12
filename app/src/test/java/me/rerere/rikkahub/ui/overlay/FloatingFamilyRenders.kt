package me.rerere.rikkahub.ui.overlay

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.Mic01
import me.rerere.rikkahub.service.agentOverlayStatus
import me.rerere.rikkahub.service.buildAgentPill
import me.rerere.rikkahub.ui.activity.AssistAction
import me.rerere.rikkahub.ui.activity.AssistDock
import me.rerere.rikkahub.ui.activity.AssistSurface
import me.rerere.rikkahub.ui.theme.LocalAppSurfaces
import me.rerere.rikkahub.ui.theme.presets.ClayDarkScheme
import me.rerere.rikkahub.ui.theme.presets.ClayLightScheme
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesDark
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesLight
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Draws the floating family to PNGs for a look by eye: the assistant bar and answer, the orb in
 * every state, the agent pill. It asserts nothing, so it is not part of the suite: the test task
 * leaves it out unless Gradle runs with -Prenders (app/build.gradle.kts), e.g.
 * `./gradlew :app:testFullDebugUnitTest -Prenders --tests '*FloatingFamilyRenders*'`. The PNGs go
 * to the folder AXON_RENDERS names, else to app/build/reports/floating-renders.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FloatingFamilyRenders {

    @get:Rule
    val compose = createComposeRule()

    private val out: File = File(System.getenv("AXON_RENDERS") ?: "build/reports/floating-renders")


    private fun save(name: String, bitmap: Bitmap) {
        out.mkdirs()
        File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun panel(dark: Boolean, name: String) {
        compose.setContent {
            MaterialTheme(colorScheme = if (dark) ClayDarkScheme else ClayLightScheme) {
                CompositionLocalProvider(LocalAppSurfaces provides if (dark) ClaySurfacesDark else ClaySurfacesLight) {
                    // A busy, mid-tone backdrop like a wallpaper or another app.
                    Box(Modifier.background(Color(0xFF8A7A66)).padding(12.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            AssistSurface(shape = RoundedCornerShape(24.dp)) {
                                Column(Modifier.padding(start = 16.dp, end = 10.dp, top = 14.dp, bottom = 6.dp)) {
                                    Text(
                                        "It is a weather widget for Baku: 17 degrees, rain possible tonight. " +
                                            "Below it are your pinned apps.",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                                        AssistAction(HugeIcons.Copy01, "Copy") {}
                                        AssistAction(HugeIcons.Copy01, "Insert") {}
                                        Spacer(Modifier.weight(1f))
                                        AssistAction(HugeIcons.Copy01, "Open in chat") {}
                                    }
                                }
                            }
                            AssistDock(
                                seeing = "Looking at One UI Home",
                                seeingIcon = HugeIcons.Eye,
                                seeingLabel = "Show",
                                onSeeing = {},
                                speakEnabled = false,
                                speakLabel = "Speak replies",
                                onSpeak = {},
                                suggestions = listOf("Summarize" to {}, "What is this?" to {}, "Translate" to {}, "Draft a reply" to {}),
                                orbState = OrbState.WORKING,
                                onHandleDrag = {},
                                onHandleDragStopped = {},
                                onHandleTap = {},
                                input = "",
                                onInput = {},
                                hint = "Ask about this screen…",
                                focusRequester = null,
                                mic = {
                                    Box(Modifier.size(40.dp), contentAlignment = androidx.compose.ui.Alignment.Center) {
                                        Icon(HugeIcons.Mic01, contentDescription = null, modifier = Modifier.size(20.dp))
                                    }
                                },
                                onSend = {},
                            )
                        }
                    }
                }
            }
        }
        save(name, compose.onRoot().captureToImage().asAndroidBitmap())
    }

    @Test
    fun `assistant bar, dark`() = panel(dark = true, name = "panel_dark")

    @Test
    fun `assistant bar, light`() = panel(dark = false, name = "panel_light")

    @Test
    fun `orb in every state`() {
        compose.setContent {
            Box(Modifier.background(Color(0xFF8A7A66)).padding(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    OrbState.entries.forEach { AxonOrb(state = it, size = 56.dp) }
                }
            }
        }
        save("orbs", compose.onRoot().captureToImage().asAndroidBitmap())
    }

    @Test
    fun `agent pill`() {
        val app: Application = ApplicationProvider.getApplicationContext()
        val views = buildAgentPill(app) {}
        val status = agentOverlayStatus("Open WhatsApp and send the photo to Mum", "tap", 8, 32)
        views.title.text = status.planStep
        views.detail.text = "Step 9 of 32"
        views.progress.setFraction(9f / 32f)
        val root = views.root
        val w = (360 * app.resources.displayMetrics.density).toInt()
        val h = (52 * app.resources.displayMetrics.density).toInt()
        val pad = (16 * app.resources.displayMetrics.density).toInt()
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        val bitmap = Bitmap.createBitmap(w + 2 * pad, h + 2 * pad, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFF8A7A66.toInt())
        canvas.translate(pad.toFloat(), pad.toFloat())
        root.draw(canvas)
        save("pill", bitmap)
    }

    @Test
    fun `floating orbs over a light and a dark app`() {
        val app: Application = ApplicationProvider.getApplicationContext()
        val d = app.resources.displayMetrics.density
        val size = (56 * d).toInt()
        val gap = (14 * d).toInt()
        val states = OrbState.entries
        val bitmap = Bitmap.createBitmap(states.size * (size + gap) + gap, 2 * (size + gap) + gap, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        listOf(0xFFF4F4F2.toInt(), 0xFF121212.toInt()).forEachIndexed { row, bg ->
            val top = row * (size + gap)
            val paint = android.graphics.Paint().apply { color = bg }
            canvas.drawRect(0f, top.toFloat(), bitmap.width.toFloat(), (top + size + 2 * gap).toFloat(), paint)
            states.forEachIndexed { i, state ->
                val view = AxonOrbView(app)
                view.state = state
                if (state == OrbState.WORKING) view.badge = "+2"
                view.measure(View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, size, size)
                canvas.save()
                canvas.translate((gap + i * (size + gap)).toFloat(), (top + gap).toFloat())
                view.draw(canvas)
                canvas.restore()
            }
        }
        save("bubbles", bitmap)
    }

    @Test
    fun `appearance preview, light and dark`() {
        compose.setContent {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(false, true).forEach { dark ->
                    MaterialTheme(colorScheme = if (dark) ClayDarkScheme else ClayLightScheme) {
                        CompositionLocalProvider(LocalAppSurfaces provides if (dark) ClaySurfacesDark else ClaySurfacesLight) {
                            Box(Modifier.background(MaterialTheme.colorScheme.surface).padding(12.dp)) {
                                me.rerere.rikkahub.ui.pages.setting.AppearancePreview()
                            }
                        }
                    }
                }
            }
        }
        save("appearance", compose.onRoot().captureToImage().asAndroidBitmap())
    }
}
