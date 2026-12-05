package me.rerere.rikkahub.data.security

/**
 * Explicit registry of the Keystore aliases this app owns.
 *
 * The keystore_* agent tools refused any alias starting with `rikkahub_` / `rikkahub.` to
 * protect app-internal credential keys from being deleted/overwritten by the model. A string
 * prefix is the wrong contract: it also blocks legitimate agent keys the user names that way
 * (e.g. `rikkahub_agent_signing`), while silently failing to protect any internal alias that
 * does not use the prefix. The registry is the precise source of truth; keep it in step with
 * every `ALIAS`/`KEY_ALIAS` constant in the app (grep: `ALIAS = "rikkahub`).
 */
object AppKeystoreAliases {

    /** Exact aliases backing live credential stores — never touchable via agent tools. */
    val RESERVED: Set<String> = setOf(
        // Codex / Gemini / Grok OAuth account stores.
        "rikkahub_codex_accounts",
        "rikkahub_gemini_accounts",
        "rikkahub_grok_accounts",
        // JS skill secrets + the portable-datastore/prefs cipher key.
        "rikkahub_skill_secrets_v1",
        "rikkahub.prefs.v1",
        // Settings › Keys (web_fetch {{key:NAME}} values).
        "axon_http_keys_v1",
        // Z1-C m1: his IMAP password (EmailAccountStore) and the key that signs every pin (the pin MAC).
        "axon_email_v1",
        "axon_pin_mac_v1",
    )

    /** True for every alias in [RESERVED]. Exact match only — no prefix rules. */
    fun isReserved(alias: String): Boolean = RESERVED.contains(alias)
}
