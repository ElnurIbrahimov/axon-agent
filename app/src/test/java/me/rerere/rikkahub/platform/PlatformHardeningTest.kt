package me.rerere.rikkahub.platform

import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * deep-10 08-F1/F3/F4 - platform hardening pins: the exported RouteActivity validates
 * conversation ids before they reach the nav stack, the unprotected QuickBoot broadcast is
 * gone from both the manifest and the receiver, and the data-sync FGS permission has a real
 * consumer again (WorkManager foreground promotion of long runs, audit 2026-10-18
 * P1.3.1/P1.3.3) rather than being a leftover.
 */
class PlatformHardeningTest {

    @Test
    fun `quickboot stays removed and the data-sync permission is justified`() {
        val app = File("src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertFalse(
            "QUICKBOOT_POWERON is not a protected broadcast (08-F3)",
            app.contains("QUICKBOOT_POWERON"),
        )
        // deep-10 08-F4 removed the permission when nothing used it; P1.3.1/P1.3.3 reintroduced
        // it WITH a consumer: BackgroundRunForeground promotes cron/workflow workers to a
        // dataSync foreground worker on API 34+ (which requires the permission to exist).
        assertTrue(
            "the dataSync permission is required by the WorkManager foreground promotion",
            app.contains("FOREGROUND_SERVICE_DATA_SYNC"),
        )
        val foreground = File("src/main/java/me/rerere/rikkahub/service/BackgroundRunForeground.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "the permission must have a real consumer",
            foreground.contains("ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC"),
        )
        val receiver = File("src/main/java/me/rerere/rikkahub/service/CronBootReceiver.kt").readText().replace("\r\n", "\n")
        assertFalse(
            "the receiver must not accept the unprotected action",
            receiver.contains("\"android.intent.action.QUICKBOOT_POWERON\") return"),
        )
        assertTrue(receiver.contains("Intent.ACTION_BOOT_COMPLETED"))
        assertTrue(receiver.contains("Intent.ACTION_MY_PACKAGE_REPLACED"))
    }

    @Test
    fun `conversation ids are validated before Uuid parse`() {
        val route = File("src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "both ingest points must validate through isSafeConversationId (08-F1)",
            route.contains("takeIf(::isSafeConversationId)"),
        )
        assertFalse(
            "the nav entry must not parse unvalidated ids",
            route.contains("id = Uuid.parse(key.id)"),
        )
        val resolver = File("src/main/java/me/rerere/rikkahub/utils/ChatStackResolver.kt").readText().replace("\r\n", "\n")
        assertTrue(resolver.contains("fun isSafeConversationId(raw: String?): Boolean"))
    }

    @Test
    fun `provider settings extras are caller-gated`() {
        // Audit 2026-10-18 P1.5.1 - the two provider-detail extras were reachable from any
        // installed app via the exported activity; they now need the same proof as the
        // quick actions (own-surface nonce or trusted caller).
        val route = File("src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(route.contains("val providerExtrasAllowed = ownSurfaceLaunch || trustedCaller"))
        assertTrue(
            route.contains("providerExtrasAllowed && intent.getBooleanExtra(EXTRA_OPEN_CODEX_SETTINGS, false)"),
        )
        assertTrue(
            route.contains("providerExtrasAllowed && intent.getBooleanExtra(EXTRA_OPEN_GEMINI_SETTINGS, false)"),
        )
    }

    @Test
    fun `cron boot receiver no longer advertises a no-op permission`() {
        // Audit 2026-10-18 P1.5.5 - RECEIVE_BOOT_COMPLETED is a normal permission every app
        // holds, so android:permission on the receiver never restricted a sender. The real
        // protection is the system-only broadcasts + the receiver's own action check.
        val app = File("src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertFalse(
            "the receiver must not carry a no-op android:permission",
            app.contains("android:permission=\"android.permission.RECEIVE_BOOT_COMPLETED\""),
        )
        assertTrue("the manifest keeps the removal rationale", app.contains("P1.5.5"))
    }

    @Test
    fun `empty invocation context is conservative about vision`() {
        // Audit 2026-10-18 P1.3.9 - the no-knowledge fallback must not claim the model can
        // see images; ChatService sets the real value on every LLM-driven dispatch.
        assertEquals(false, ToolInvocationContext.EMPTY.modelCanSeeImages)
        assertFalse(ToolInvocationContext().modelCanSeeImages)
    }

    @Test
    fun `the removed nearby-wifi permission documents why`() {
        val web = File("../web/src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertFalse(
            "NEARBY_WIFI_DEVICES has no consumer in this codebase (08-F4)",
            web.contains("<uses-permission android:name=\"android.permission.NEARBY_WIFI_DEVICES\""),
        )
        assertTrue("the removal keeps its rationale", web.contains("deep-10 08-F4"))
    }

    @Test
    fun `webview local-file access is off and never switched on`() {
        // Audit 2026-10-18 P1.5.2 - default deny + scoped grant for skill webview cards.
        val config = File(
            "src/main/java/me/rerere/rikkahub/browser/BrowserWebViewConfig.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(config.contains("allowFileAccess = false"))
        assertTrue(config.contains("allowFileAccessFromFileURLs = false"))
        assertTrue(config.contains("MIXED_CONTENT_NEVER_ALLOW"))
        assertFalse("compatibility mixed content must stay gone", config.contains("MIXED_CONTENT_COMPATIBILITY_MODE"))
        // Skill pages are served from their own https origin (SkillPageServing): no code path
        // turns file access on, so there is no grant to scope.
        assertFalse(config.contains("allowFileAccessFromFileURLs = true"))
        val view = File("src/main/java/me/rerere/rikkahub/browser/BrowserView.kt").readText().replace("\r\n", "\n")
        assertFalse(view.contains("allowFileAccess = true"))
    }

    @Test
    fun `sensitive activities are shielded from screenshots and recents`() {
        // Audit 2026-10-18 P1.5.3 - QuickAsk / Browser / ToolHost used to be screenshot-able
        // even when the main route was shielded.
        listOf(
            "src/main/java/me/rerere/rikkahub/ui/activity/QuickAskActivity.kt",
            "src/main/java/me/rerere/rikkahub/browser/BrowserActivity.kt",
            "src/main/java/me/rerere/rikkahub/data/ai/tools/local/ToolHostActivity.kt",
        ).forEach { path ->
            val src = File(path).readText().replace("\r\n", "\n")
            assertTrue("$path must set FLAG_SECURE", src.contains("FLAG_SECURE"))
        }
    }

    @Test
    fun `shortcut caller trust has no hardcoded system-package backdoor`() {
        // Audit 2026-10-18 P1.5.4 - `android` / `com.android.shell` were blanket-trusted as
        // "system-mediated" callers: any ADB shell / system-UID start passed the gate.
        val src = File("src/main/java/me/rerere/rikkahub/ui/activity/ShortcutHandlerActivity.kt").readText().replace("\r\n", "\n")
        assertFalse("no hardcoded shell trust", src.contains("add(\"com.android.shell\")"))
        assertFalse("no hardcoded android-package trust", src.contains("add(\"android\")"))
        assertTrue("the trust boundary is HOME apps + self", src.contains("caller == selfPackage || caller in homePackages"))
    }

    @Test
    fun `supply chain serves mermaid from the phone and installs conditional headers`() {
        // The web workbench draws Mermaid with the copy the APK ships, not a CDN import, and its
        // previews load the sandboxed preview page instead of inheriting the app's policy via srcdoc.
        val webUi = File("../web-ui/app/components/workbench/workbench-host.tsx").readText().replace("\r\n", "\n")
        assertFalse("no mermaid from a CDN", webUi.contains("esm.sh/mermaid"))
        assertTrue("mermaid is the phone's bundled copy", webUi.contains("\"/vendor/mermaid.min.js\""))
        assertFalse("previews no longer use srcdoc", webUi.contains("srcDoc="))
        val entry = File("../web/src/main/java/me/rerere/rikkahub/webserver/Entry.kt").readText().replace("\r\n", "\n")
        assertTrue("conditional-headers dependency is actually installed", entry.contains("ConditionalHeaders"))
        val doc = File("../docs/references/distribution-and-permissions.md")
        assertTrue("distribution posture documented", doc.isFile)
        val text = doc.readText().replace("\r\n", "\n")
        assertTrue("sideload-only is stated", text.contains("sideload-only"))
        assertTrue("permission inventory present", text.contains("Permission inventory"))
        assertTrue("Play position stated", text.contains("Play policy position"))
        assertTrue("foss flavor deviation disclosed", text.contains("foss"))
        assertTrue("mDNS absence documented", text.contains("mDNS"))
    }

    @Test
    fun `model-written previews render in a WebView locked to the app`() {
        fun src(path: String) = File(path).readText().replace("\r\n", "\n")
        val preview = src("src/main/java/me/rerere/rikkahub/ui/components/richtext/HighlightCodeBlock.kt")
        val mermaid = src("src/main/java/me/rerere/rikkahub/ui/components/richtext/Mermaid.kt")
        val page = src("src/main/java/me/rerere/rikkahub/ui/pages/webview/WebViewPage.kt")
        assertTrue("the ```html preview card", preview.contains("appOnly = true"))
        assertTrue("mermaid diagrams", mermaid.contains("appOnly = true"))
        assertTrue("the full-screen view of model-written content", page.contains("appOnly = url.isEmpty()"))
        val webView = src("src/main/java/me/rerere/rikkahub/ui/components/webview/WebView.kt")
        assertTrue(webView.contains("MyWebViewClient(state, appOnly)"))
        assertTrue(webView.contains("override fun shouldOverrideUrlLoading"))
        // The client those call sites get is the one installed on the WebView, and its request
        // branch is the locked one (AppOnlyWebViewClientTest drives it).
        assertTrue(webView.contains("val webViewClient = remember(appOnly) { MyWebViewClient(state, appOnly) }"))
        assertTrue(webView.contains("this.webViewClient = webViewClient"))
        assertTrue(webView.contains("AppOnlyRequest.BLOCK -> blockedResponse()"))
        // The guard at document start in every frame: the only thing that reaches a fresh child
        // frame's constructors (ArtifactCspTest checks the guard's text, not its registration).
        assertTrue(
            "the document-start guard is registered on app-only WebViews",
            webView.contains(
                "if (appOnly && androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {\n" +
                    "                            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(this, me.rerere.rikkahub.utils.WEB_SINK_GUARD_JS, setOf(\"*\"))",
            ),
        )
    }

    @Test
    fun `every model-written page goes through the one policy wrapper`() {
        // ArtifactCspTest.cspAndGuardAreFirstWhateverTheHead: withArtifactCsp puts the CSP and the
        // sink guard first. Each renderer of model text must use it.
        fun src(path: String) = File(path).readText().replace("\r\n", "\n")
        val preview = src("src/main/java/me/rerere/rikkahub/ui/components/richtext/HighlightCodeBlock.kt")
        assertTrue("the ```html card", preview.contains("data = me.rerere.rikkahub.ui.pages.webview.codePreviewDocument(code = code, language = language)"))
        val page = src("src/main/java/me/rerere/rikkahub/ui/pages/webview/WebViewPage.kt")
        assertTrue("codePreviewDocument wraps", page.contains("internal fun codePreviewDocument(code: String, language: String): String = withArtifactCsp("))
        assertTrue("the full-screen view and artifacts", page.contains("WebViewContentCache.load(context.cacheDir, contentId)?.let(::withArtifactCsp)"))
        assertTrue("mermaid", src("src/main/java/me/rerere/rikkahub/ui/components/richtext/Mermaid.kt").contains("me.rerere.rikkahub.ui.pages.webview.withArtifactCsp("))
        assertTrue(
            "JS skills share the same sink guard",
            src("src/main/java/me/rerere/rikkahub/skills/js/JsSkillRunner.kt").contains("val prelude = me.rerere.rikkahub.utils.WEB_SINK_GUARD"),
        )
    }

    @Test
    fun `every WebView client survives the renderer dying`() {
        // On API 26+ the app's WebViews share one renderer process. When it dies every attached
        // WebView is told, and a client that keeps the default (false) kills the whole app, even
        // when another WebView (a huge document in the engine) caused it.
        val clients = File("src/main/java").walkTopDown()
            .filter { it.isFile && it.name.endsWith(".kt") }
            .map { it to it.readText().replace("\r\n", "\n") }
            .filter { (_, text) -> text.contains("WebViewClient()") }
            .toList()
        assertTrue("the five WebView owners are found", clients.size >= 5)
        for ((file, text) in clients) {
            val made = Regex("""WebViewClient\(\)""").findAll(text).count()
            val overrides = Regex("""override fun onRenderProcessGone\(""").findAll(text).map { it.range.first }.toList()
            assertEquals("${file.name}: each WebViewClient overrides onRenderProcessGone", made, overrides.size)
            for (start in overrides) {
                val body = text.substring(start, minOf(text.length, start + 900)).let { b ->
                    b.indexOf("override fun", startIndex = 10).takeIf { it > 0 }?.let { b.substring(0, it) } ?: b
                }
                assertTrue("${file.name}: onRenderProcessGone answers true", body.contains("return true") || body.contains("= true"))
                assertFalse("${file.name}: onRenderProcessGone never answers false", body.contains("return false"))
            }
        }
    }

    @Test
    fun `the mood dashboard never puts URL data into its DOM as markup`() {
        // dashboard.html reads ?data= (base64 JSON) into localStorage and lists it: a comment
        // or a date key written into innerHTML ran as script. Its list is built from nodes.
        val dashboard = File("src/main/assets/default-skills/mood-tracker/assets/dashboard.html").readText().replace("\r\n", "\n")
        assertTrue("no innerHTML at all", !dashboard.contains("innerHTML"))
        assertTrue("no inline handler built from a key", !dashboard.contains("onclick=\"deleteEntry("))
        assertTrue(dashboard.contains("comment.textContent = item.comment || 'No notes.';"))
        assertTrue(dashboard.contains("del.addEventListener('click', () => deleteEntry(d));"))
    }
}