package me.rerere.rikkahub.web

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.6.6/P0.6.5 - the web conversation search must be scoped exactly like
 * the sidebar list (active assistant; incognito hidden by the search layer), and the
 * documented security posture must state the LAN transport truthfully (HTTPS through the TLS
 * front, with the certificate check the owner does).
 */
class ConversationSearchScopeTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `message search is scoped to the active assistant`() {
        val routes = repoFile(
            "app/src/main/java/me/rerere/rikkahub/web/routes/ConversationRoutes.kt",
        ).readText().replace("\r\n", "\n")
        val searchRoute = routes
            .substringAfter("GET /api/conversations/search")
            .substringBefore("// GET /api/conversations/{id}")
        assertTrue(
            "search must read the active assistant from settings: $searchRoute",
            searchRoute.contains("settingsStore.settingsFlowRaw.first()"),
        )
        assertTrue(
            "search must pass the assistant scope through to the repository",
            searchRoute.contains("searchMessages(query, assistantId = settings.assistantId)"),
        )
    }

    @Test
    fun `web approval card shows the call and never uses window prompt`() {
        // Audit 2026-10-18 P0.6.7 - approving from the browser must show the tool and its
        // arguments, and the deny path must not use window.prompt (which hid the call).
        val card = repoFile("web-ui/app/components/message/parts/tool-part.tsx").readText().replace("\r\n", "\n")
        assertTrue(card.contains("tool_part.approval_args_label"))
        assertTrue(card.contains("tool_part.approval_deny_confirm"))
        assertTrue(card.contains("tool.toolName"))
        assertFalse("window.prompt must not be the deny path", card.contains("window.prompt("))
        val en = repoFile("web-ui/app/locales/en-US/message.json").readText().replace("\r\n", "\n")
        val zh = repoFile("web-ui/app/locales/zh-CN/message.json").readText().replace("\r\n", "\n")
        listOf("approval_required", "approval_args_label", "approval_deny_confirm").forEach { key ->
            assertTrue("en message.json missing $key", en.contains("\"$key\""))
            assertTrue("zh message.json missing $key", zh.contains("\"$key\""))
        }
    }

    @Test
    fun `a locked chat is absent from every web conversation route`() {
        // A locked chat opens only behind the phone's lock; the web token is not that.
        val routes = repoFile(
            "app/src/main/java/me/rerere/rikkahub/web/routes/ConversationRoutes.kt",
        ).readText().replace("\r\n", "\n")
        val byId = Regex("""toUuid\("conversation id"\)""").findAll(routes).count()
        val guarded = Regex("""toUuid\("conversation id"\)\.also \{ requireNotLocked\(it\) \}""").findAll(routes).count()
        assertTrue("there are per-chat routes", byId > 10)
        assertTrue("every per-chat route refuses a locked chat ($guarded of $byId)", guarded == byId)
        val listRoutes = routes.substringAfter("route(\"/conversations\")").substringBefore("// GET /api/conversations/{id}")
        assertTrue(
            "list, paged and search hide locked chats",
            Regex("""lockedChatIds""").findAll(listRoutes).count() >= 3,
        )
        val stream = routes.substringAfter("sse(\"/{id}/stream\")").take(800)
        assertTrue("the live stream refuses a locked chat", stream.contains("uuid.toString() in lockedIds()"))
        assertTrue("the live stream refuses an incognito chat", stream.contains("isEphemeral"))
    }

    @Test
    fun `web settings screen lists and revokes named sessions`() {
        // Audit 2026-10-18 P0.6.2 - the phone settings screen is where a session is
        // revoked: it reads the same JSON the server writes and lists name + last seen.
        val page = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingWebPage.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(page.contains("setting_page_web_server_sessions_title"))
        // The server's own WebSessions (a Koin single), so a revoke takes effect at once.
        assertTrue(page.contains("val sharedSessions: WebSessions = koinInject()"))
        assertTrue(page.contains("revokeWebSession(session.id)"))
        assertTrue(page.contains("setting_page_web_server_sessions_last_seen"))
        val en = repoFile("app/src/main/res/values/strings.xml").readText().replace("\r\n", "\n")
        val zh = repoFile("app/src/main/res/values-zh/strings.xml").readText().replace("\r\n", "\n")
        listOf(
            "setting_page_web_server_sessions_title",
            "setting_page_web_server_sessions_desc",
            "setting_page_web_server_sessions_empty",
            "setting_page_web_server_sessions_last_seen",
            "setting_page_web_server_sessions_revoke",
            "setting_page_web_server_sessions_revoked",
        ).forEach { key ->
            assertTrue("en strings missing $key", en.contains("name=\"$key\""))
            assertTrue("zh strings missing $key", zh.contains("name=\"$key\""))
        }
    }

    @Test
    fun `web companion docs state transport and auth truthfully`() {
        val doc = repoFile("docs/references/web-companion.md").readText().replace("\r\n", "\n")
        // LAN mode is HTTPS through the TLS front; the doc says so and how to check the certificate.
        assertTrue(doc.contains("Transport is HTTPS in LAN mode"))
        assertFalse(doc.contains("cleartext HTTP in LAN mode"))
        assertTrue(doc.contains("Plain `http://` on the Wi-Fi port gets no answer"))
        assertTrue(doc.contains("fingerprint (tap copies it)"))
        // P0.6.1: logout revokes server-side, and the doc says so.
        assertTrue(doc.contains("/api/auth/revoke"))
        assertTrue(doc.contains("expires the cookie"))
        // P0.6.6: search scoping stated.
        assertTrue(doc.contains("scoped to the active assistant"))
        // PWA secure-context caveat (no false installability claim behind a certificate warning).
        assertTrue(doc.contains("secure context"))
    }
}
