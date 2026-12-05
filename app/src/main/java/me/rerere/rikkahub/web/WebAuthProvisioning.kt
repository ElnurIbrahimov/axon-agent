package me.rerere.rikkahub.web

import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.datastore.SettingsStore

/**
 * The result of reconciling stored web-auth settings with the security-round invariant:
 * a running server ALWAYS has a password and the gate on.
 */
internal data class WebAuthProvision(
    val changed: Boolean,
    val jwtEnabled: Boolean,
    val password: String,
)

/** 18 random bytes -> 24 base64url chars (144 bits); url-safe so it survives copy/paste. */
internal fun generateWebAuthPassword(random: SecureRandom = SecureRandom()): String {
    val bytes = ByteArray(18).also { random.nextBytes(it) }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/**
 * Pure provisioning core (covered by WebAuthProvisioningTest): a blank password is
 * replaced with a generated one and the gate is forced on; a configured state is left
 * byte-identical.
 */
internal fun provisionWebAuth(
    jwtEnabled: Boolean,
    password: String,
    generate: () -> String,
): WebAuthProvision {
    val needsPassword = password.isBlank()
    val needsGate = !jwtEnabled
    if (!needsPassword && !needsGate) {
        return WebAuthProvision(changed = false, jwtEnabled = jwtEnabled, password = password)
    }
    return WebAuthProvision(
        changed = true,
        jwtEnabled = true,
        password = if (needsPassword) generate() else password,
    )
}

/**
 * Ensures the web server never runs unauthenticated: called on every server-start path
 * before the socket opens. Idempotent; returns true when stored settings changed. The
 * generated password is surfaced by the existing web-settings password field - it is
 * never logged.
 */
internal suspend fun ensureWebAuthConfigured(settingsStore: SettingsStore): Boolean {
    val current = settingsStore.settingsFlowRaw.first()
    val provision = provisionWebAuth(
        jwtEnabled = current.webServerJwtEnabled,
        password = current.webServerAccessPassword,
        generate = { generateWebAuthPassword() },
    )
    if (provision.changed) {
        settingsStore.update {
            it.copy(
                webServerJwtEnabled = provision.jwtEnabled,
                webServerAccessPassword = provision.password,
            )
        }
    }
    return provision.changed
}
