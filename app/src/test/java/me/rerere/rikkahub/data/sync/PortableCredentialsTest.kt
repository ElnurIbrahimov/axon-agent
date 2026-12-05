package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.data.datastore.secure.HttpKey
import me.rerere.rikkahub.data.datastore.secure.HttpKeyInfo
import me.rerere.rikkahub.data.datastore.secure.HttpKeyLookup
import me.rerere.rikkahub.data.datastore.secure.HttpKeySaveResult
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 03-F1 - portable credential snapshots: the plaintext-JSON copies that make the
 * credentials toggle restore Telegram / video-gen config across installs (the raw encrypted
 * stores cannot decrypt off-device). Pure mapping + wiring pins.
 */
class PortableCredentialsTest {

    private fun repoFile(relative: String): java.io.File {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (java.io.File(dir, "settings.gradle.kts").exists()) return java.io.File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `telegram snapshot round-trips every config field into a merge`() {
        val original = TelegramBotConfig(
            token = "123:ABC",
            enabled = true,
            defaultChatId = 42L,
            whitelist = setOf(1L, 2L),
            assistantId = "a-1",
            customCommands = listOf("ping" to "Ping the bot"),
            streamScreenshots = true,
            proxyEnabled = true,
            proxyType = "SOCKS5",
            proxyHost = "127.0.0.1",
            proxyPort = 1080,
            proxyUsername = "u",
            proxyPassword = "p",
        )
        val snap = PortableCredentials.telegramSnapshot(original)
        val merged = PortableCredentials.mergeTelegram(TelegramBotConfig(), snap)
        assertEquals(original.token, merged.token)
        assertEquals(original.enabled, merged.enabled)
        assertEquals(original.defaultChatId, merged.defaultChatId)
        assertEquals(original.whitelist, merged.whitelist)
        assertEquals(original.assistantId, merged.assistantId)
        assertEquals(original.customCommands, merged.customCommands)
        assertEquals(original.proxyHost, merged.proxyHost)
        assertEquals(original.proxyPort, merged.proxyPort)
        assertEquals(original.proxyPassword, merged.proxyPassword)
    }

    @Test
    fun `malformed custom-command pairs are dropped, not crashed on`() {
        val snap = PortableCredentials.TelegramSnapshot(
            customCommands = listOf(listOf("x"), listOf("a", "b")),
        )
        val merged = PortableCredentials.mergeTelegram(TelegramBotConfig(), snap)
        assertEquals(listOf("a" to "b"), merged.customCommands)
    }

    @Test
    fun `video snapshot drops blank keys and keeps per-provider mapping`() {
        val cfg = me.rerere.rikkahub.videogen.VideoGenConfig(
            provider = me.rerere.rikkahub.videogen.VideoGenProvider.ALIYUN,
            apiKeys = mapOf(
                me.rerere.rikkahub.videogen.VideoGenProvider.ALIYUN to "k1",
                me.rerere.rikkahub.videogen.VideoGenProvider.MINIMAX to "",
            ),
            models = mapOf(me.rerere.rikkahub.videogen.VideoGenProvider.ALIYUN to "m1"),
        )
        val snap = PortableCredentials.videoGenSnapshot(cfg)
        assertEquals("aliyun", snap.provider)
        assertEquals("k1", snap.apiKeys["aliyun"])
        assertTrue("blank keys are dropped", "minimax" !in snap.apiKeys)
        assertEquals("m1", snap.models["aliyun"])
    }

    /**
     * Z1-C C1: the video region (base_url_<provider>) and the daily media caps (daily_cap_<kind>)
     * live only in the sealed video_gen store, so a reinstall plus a credentials restore must
     * bring them back with the keys: export → snapshot JSON → apply.
     */
    @Test
    fun `video snapshot carries the region and the daily caps through a restore`() {
        val stored = mapOf<String, Any?>(
            "base_url_minimax" to "https://api.minimax.io",
            "daily_cap_video" to "3",
            "daily_cap_image" to "20",
            "image_provider" to "openai",
            "music_api_key_suno" to "s1",
            "api_key_minimax" to "kept-in-apiKeys",
            "provider" to "minimax",
            "daily_cap_music" to "",
        )
        val exported = me.rerere.rikkahub.videogen.mediaEntriesOf(stored)
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val wire = json.encodeToString(PortableCredentials.VideoGenSnapshot.serializer(), PortableCredentials.VideoGenSnapshot(media = exported))
        val restored = json.decodeFromString(PortableCredentials.VideoGenSnapshot.serializer(), wire)
        val applied = me.rerere.rikkahub.videogen.allowedMediaEntries(restored.media)

        assertEquals("https://api.minimax.io", applied["base_url_minimax"])
        assertEquals("3", applied["daily_cap_video"])
        assertEquals("20", applied["daily_cap_image"])
        assertEquals("openai", applied["image_provider"])
        assertEquals("s1", applied["music_api_key_suno"])
        assertFalse("video keys travel in apiKeys, not media", "api_key_minimax" in applied)
        assertFalse("provider travels on its own", "provider" in applied)
        assertFalse("a blank entry is not carried", "daily_cap_music" in applied)
        assertFalse(
            "an unknown name in a snapshot is never applied",
            "evil_key" in me.rerere.rikkahub.videogen.allowedMediaEntries(mapOf("evil_key" to "x")),
        )
    }

    @Test
    fun `restore snapshots are sealed at rest and legacy plaintext still applies`() {
        // Audit 2026-10-18 P0.4.5 - the stager seals the snapshot before it lands under
        // files/, so a crash loop cannot leave the Telegram token / video API keys in the
        // clear. The envelope is self-describing, so a legacy plaintext snapshot (staged by
        // an older build) still applies.
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val provider = me.rerere.rikkahub.data.datastore.secure.SecretKeyProvider { key }
        val plain = """{"token":"123:ABC","proxyPassword":"hunter2"}""".toByteArray()

        val sealed = PortableCredentials.sealSnapshot(plain, provider)
        assertTrue(
            "sealed snapshot must carry the cipher envelope",
            me.rerere.rikkahub.data.datastore.secure.PrefsFileCipher.isWrapped(sealed),
        )
        assertTrue(
            "the token must not be readable in the sealed bytes",
            !sealed.decodeToString().contains("123:ABC"),
        )
        org.junit.Assert.assertArrayEquals(
            plain,
            PortableCredentials.unsealSnapshot(sealed, provider),
        )
        // Legacy plaintext passes through unchanged.
        org.junit.Assert.assertArrayEquals(
            plain,
            PortableCredentials.unsealSnapshot(plain, provider),
        )
    }

    @Test
    fun `wiring pins - export entries, stage allowlist, boot apply, deny list`() {
        val backup = repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt").readText().replace("\r\n", "\n")
        assertTrue(backup.contains("PortableCredentials.TELEGRAM_ENTRY"))
        assertTrue(backup.contains("PortableCredentials.VIDEO_ENTRY"))
        assertTrue(backup.contains("isPortableCredentialEntry(entry.name)"))
        // dig 07 F-05 - the restore classification must count portable credentials as
        // credentials, not as plain files.
        assertTrue(backup.contains("isPortableCredentialEntry(entry.name) -> restoredCredentials = true"))
        assertTrue(backup.contains("suspend fun applyPortableCredentials()"))

        val pending = repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/PendingRestore.kt").readText().replace("\r\n", "\n")
        assertTrue(pending.contains("scrubCredentialPayloads"))

        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertTrue(app.contains("applyPortableCredentialsAfterRestore()"))

        val paths = repoFile("app/src/main/java/me/rerere/rikkahub/data/files/CredentialPaths.kt").readText().replace("\r\n", "\n")
        assertTrue(paths.contains("\"portable-datastore\""))
        // Audit 2026-10-18 P0.4.5 - the stager seals before install; the apply path unseals.
        assertTrue(
            "BackupManager must seal portable credential entries at rest",
            backup.contains("PrefsFileCipher.wrap("),
        )
        assertTrue(
            "applyPending must unseal snapshots",
            repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/PortableCredentials.kt")
                .readText().replace("\r\n", "\n")
                .contains("unsealSnapshot("),
        )
    }

    private class Keys(private vararg val keys: HttpKey, private val unopenable: List<String> = emptyList()) : HttpKeyLookup {
        override fun list() = keys.map { HttpKeyInfo(it.name, it.hosts) } + unopenable.map { HttpKeyInfo(it, listOf("x.io")) }
        override fun get(name: String) = keys.firstOrNull { it.name == name }
    }

    @Test
    fun `a restored credential snapshot is sealed in memory and written once`() {
        val plain = """{"keys":[{"name":"github","value":"ghp_value"}]}""".toByteArray()

        val (sealed, read) = sealPortableEntry(java.io.ByteArrayInputStream(plain), maxBytes = 1_000) { bytes ->
            "SEALED".toByteArray() + bytes.reversedArray()
        }

        assertEquals(plain.size.toLong(), read)
        assertTrue(String(sealed).startsWith("SEALED"))
        assertFalse("only the sealed bytes come out", String(sealed).contains("ghp_value"))
        assertTrue(
            "the size cap still holds",
            runCatching { sealPortableEntry(java.io.ByteArrayInputStream(plain), maxBytes = 10) { it } }.isFailure,
        )
        // The restore no longer writes the plaintext to disk and re-reads it to seal it.
        val backup = repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt").readText().replace("\r\n", "\n")
        assertTrue(backup.contains("sealPortableEntry("))
        assertFalse(backup.contains("target.readBytes()"))
    }

    @Test
    fun keysOnlyInCredentialExport() {
        // The credentials snapshot carries Settings › Keys opened, hosts included; a key this
        // phone cannot open is left out rather than written blank.
        val snapshot = PortableCredentials.httpKeysSnapshot(
            Keys(HttpKey("github", "ghp_value", listOf("api.github.com")), unopenable = listOf("lost")),
        )
        assertEquals(listOf(PortableCredentials.HttpKeySecret("github", "ghp_value", listOf("api.github.com"))), snapshot.keys)

        // It is written only inside the credentials toggle, beside secrets.json: a plain archive never has it.
        val backup = repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt").readText().replace("\r\n", "\n")
        val credentialsOnly = backup.substringAfter("if (includeCredentials) {").substringBefore("val storeNames")
        assertTrue(credentialsOnly.contains("PortableCredentials.HTTP_KEYS_ENTRY"))
        assertEquals(
            "the keys entry is written in one place only",
            1,
            Regex("putEntry\\(\\s*PortableCredentials\\.HTTP_KEYS_ENTRY").findAll(backup).count(),
        )
        assertEquals("portable-datastore/http_keys.json", PortableCredentials.HTTP_KEYS_ENTRY)
        assertTrue("a trusted restore installs it for the next launch", isPortableCredentialEntry(PortableCredentials.HTTP_KEYS_ENTRY))
    }

    @Test
    fun untrustedRestoreDropsKeys() {
        assertTrue(untrustedArchiveDrops(PortableCredentials.HTTP_KEYS_ENTRY))
    }

    @Test
    fun `restored keys are re-sealed through the store, and a keystore outage keeps the file for the next launch`() {
        val snapshot = PortableCredentials.HttpKeysSnapshot(
            listOf(PortableCredentials.HttpKeySecret("github", "ghp_value", listOf("api.github.com"))),
        )
        val saved = mutableListOf<Triple<String, String, List<String>>>()

        val done = PortableCredentials.applyHttpKeys(snapshot) { name, value, hosts ->
            saved += Triple(name, value, hosts)
            HttpKeySaveResult.SAVED
        }
        val retry = PortableCredentials.applyHttpKeys(snapshot) { _, _, _ -> HttpKeySaveResult.STORE_UNAVAILABLE }

        assertTrue(done)
        assertEquals(listOf(Triple("github", "ghp_value", listOf("api.github.com"))), saved)
        assertFalse("nothing sealed: keep the snapshot and try again", retry)
    }

    private class Mail(private val account: me.rerere.rikkahub.data.email.EmailAccount?) : me.rerere.rikkahub.data.email.EmailAccountLookup {
        override fun info() = account?.info
        override fun account() = account
    }

    @Test
    fun emailOnlyInCredentialExport() {
        // The credentials snapshot carries the account opened, app password included; with no
        // account (or one this phone cannot open) there is nothing to write.
        val account = me.rerere.rikkahub.data.email.EmailAccount(
            "imap.gmail.com", 993, me.rerere.rikkahub.data.email.EmailSecurity.TLS, "me@gmail.com", "abcd efgh ijkl mnop",
        )
        val snapshot = PortableCredentials.emailSnapshot(Mail(account))!!
        assertEquals(
            PortableCredentials.EmailAccountSecret("imap.gmail.com", 993, "TLS", "me@gmail.com", "abcd efgh ijkl mnop"),
            snapshot,
        )
        assertFalse("never printed", snapshot.toString().contains("abcd"))
        assertEquals(null, PortableCredentials.emailSnapshot(Mail(null)))

        // Written only inside the credentials toggle, beside secrets.json: a plain archive never has it.
        val backup = repoFile("app/src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt").readText().replace("\r\n", "\n")
        val credentialsOnly = backup.substringAfter("if (includeCredentials) {").substringBefore("val storeNames")
        assertTrue(credentialsOnly.contains("PortableCredentials.EMAIL_ENTRY"))
        assertEquals("written in one place only", 1, Regex("PortableCredentials\\.EMAIL_ENTRY,").findAll(backup).count())
        assertEquals("portable-datastore/email_account.json", PortableCredentials.EMAIL_ENTRY)
        assertTrue("a trusted restore installs it for the next launch", isPortableCredentialEntry(PortableCredentials.EMAIL_ENTRY))
        assertTrue("an untrusted (WebDAV/S3) restore drops it", untrustedArchiveDrops(PortableCredentials.EMAIL_ENTRY))

        // The next launch re-seals it through the store; a Keystore outage keeps the file for a retry.
        val saved = mutableListOf<String>()
        assertTrue(PortableCredentials.applyEmail(snapshot) { host, port, security, user, password ->
            saved += "$host:$port:$security:$user:$password"
            me.rerere.rikkahub.data.email.EmailSaveResult.SAVED
        })
        assertEquals(listOf("imap.gmail.com:993:TLS:me@gmail.com:abcd efgh ijkl mnop"), saved)
        assertFalse(PortableCredentials.applyEmail(snapshot) { _, _, _, _, _ -> me.rerere.rikkahub.data.email.EmailSaveResult.STORE_UNAVAILABLE })
        assertTrue(
            "an entry naming no known encryption is dropped, never saved",
            PortableCredentials.applyEmail(snapshot.copy(security = "NONE")) { _, _, _, _, _ -> error("must not save") },
        )
    }
}
