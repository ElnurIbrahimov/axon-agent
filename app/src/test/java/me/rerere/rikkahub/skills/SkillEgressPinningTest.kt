package me.rerere.rikkahub.skills

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 1.6 - both skill fetchers used to run a DNS pre-check and then fetch with an
 * unguarded client, which resolves the name a second time. A rebinding host answers the check
 * with a public address and the connection with a private one. The fix routes both through
 * `withEgressGuard()`, whose GuardedDns is the client's resolver, so the address that was
 * checked is the address that gets connected to.
 *
 * Pinned as source because both fetchers need a live endpoint to drive end to end; the address
 * policy itself is covered behaviourally by GuardedDnsTest and the fail-closed cases in
 * SkillUrlImporterTest / RenderReaderGuardTest.
 */
class SkillEgressPinningTest {

    private fun repoFile(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative).readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `the skill url importer fetches through the guarded client`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/skills/SkillUrlImporter.kt")
        assertTrue(
            "importer must build a guarded client",
            src.contains("httpClient.withEgressGuard()"),
        )
        assertTrue(
            "the importer's fetch must use it, not the raw client",
            src.contains("guardedClient.newCall(req)"),
        )
        assertTrue(
            "an unresolvable host must fail closed",
            src.contains(".getOrDefault(true)"),
        )
    }

    @Test
    fun `the skill catalog fetcher fetches through the guarded client`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/skills/RemoteSkillCatalogFetcher.kt")
        assertTrue(src.contains("httpClient.withEgressGuard()"))
        assertTrue(src.contains("guardedClient.newCall(req)"))
        assertTrue(src.contains(".getOrDefault(true)"))
    }
}
