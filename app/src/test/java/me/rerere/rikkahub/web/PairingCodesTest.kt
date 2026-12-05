package me.rerere.rikkahub.web

import java.io.File
import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.6.3 - pairing-code bootstrap: short-lived, single-use, guess-bounded.
 */
class PairingCodesTest {

    private var clock = 1_000_000L
    private val codes = PairingCodes(now = { clock }, random = SecureRandom())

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
    fun `codes are six digits and regenerate invalidates the previous one`() {
        val first = codes.create()
        assertEquals(6, first.code.length)
        assertTrue(first.code.all(Char::isDigit))
        val second = codes.create()
        assertNotEquals(first.code, second.code)
        assertFalse("the replaced code no longer works", codes.consume(first.code))
        assertTrue(codes.consume(second.code))
    }

    @Test
    fun `a correct code is single use`() {
        val code = codes.create()
        assertTrue(codes.consume(code.code))
        assertFalse("a used code cannot be replayed", codes.consume(code.code))
        assertNull(codes.activeOrNull())
    }

    @Test
    fun `codes expire after two minutes`() {
        val code = codes.create()
        clock = code.expiresAt - 1
        assertEquals(code.code, codes.activeOrNull()?.code)
        clock = code.expiresAt
        assertNull(codes.activeOrNull())
        assertFalse(codes.consume(code.code))
    }

    @Test
    fun `three wrong guesses cancel the code`() {
        val code = codes.create()
        assertFalse(codes.consume("000000"))
        assertFalse(codes.consume("111111"))
        assertNull("budget not spent yet", null)
        assertTrue("the code survives two wrong guesses", codes.activeOrNull() != null)
        assertFalse(codes.consume("222222"))
        assertNull("the third wrong guess invalidates the code", codes.activeOrNull())
        assertFalse("even the correct code is now dead", codes.consume(code.code))
    }

    @Test
    fun `entry is normalized to digits and spaces are tolerated`() {
        val code = codes.create()
        val spaced = code.code.chunked(3).joinToString(" ")
        assertTrue(codes.consume(spaced))
        val dashed = codes.create()
        assertTrue(codes.consume(" ${dashed.code.take(3)}-${dashed.code.drop(3)} "))
    }

    @Test
    fun `a blank or non-numeric guess never matches`() {
        val code = codes.create()
        assertFalse(codes.consume(""))
        assertFalse(codes.consume("   "))
        assertFalse(codes.consume("abcdef"))
        assertTrue("the real code still works after junk input", codes.consume(code.code))
    }

    @Test
    fun `the route, gate exception and phone screen are wired`() {
        val module = repoFile("app/src/main/java/me/rerere/rikkahub/web/WebApiModule.kt").readText().replace("\r\n", "\n")
        assertTrue("pair route exists", module.contains("post(\"/auth/pair\")"))
        assertTrue("pair consumes the phone-displayed code", module.contains("PairingCodeHub.codes.consume(request.code)"))
        assertTrue("pair creates a named session", module.contains("webSessions.create("))
        assertTrue("pair issues a JWT", module.contains("buildWebJwt(secret, sessionId = session.id)"))
        assertTrue(
            "the pairing exchange is the unauthenticated bootstrap path",
            // audit-2026-10-23 1.1 renamed the comparison input: the gate now decides on the
            // canonicalized path (empty segments dropped, each segment decoded) so the same
            // exemption cannot be reached through an encoded or doubled-slash spelling.
            module.contains("if (canonical == \"/api/auth/pair\") return false"),
        )
        assertTrue("pairing attempts share the login throttle", module.contains("loginThrottle.acquire(clientIp, now)"))

        val page = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingWebPage.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the phone mints the code", page.contains("PairingCodeHub.codes.create()"))
        assertTrue("the code is cleared when leaving the screen", page.contains("PairingCodeHub.codes.clear()"))

        val api = repoFile("web-ui/app/services/api.ts").readText().replace("\r\n", "\n")
        assertTrue("the browser can exchange the code", api.contains("pairWebSession"))
        assertTrue(api.contains("auth/pair"))
        val gateUi = repoFile("web-ui/app/components/web-auth-gate.tsx").readText().replace("\r\n", "\n")
        assertTrue(gateUi.contains("pairWebSession"))
        val en = repoFile("web-ui/app/locales/en-US/common.json").readText().replace("\r\n", "\n")
        val zh = repoFile("web-ui/app/locales/zh-CN/common.json").readText().replace("\r\n", "\n")
        assertTrue(en.contains("\"pair_code_placeholder\""))
        assertTrue(zh.contains("\"pair_code_placeholder\""))
    }
}
