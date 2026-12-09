package me.rerere.ai.agent.ports

/**
 * First port of the future `:agent` module.
 *
 * The generation loop is a library-shaped component, but its user-visible status strings
 * currently come from `:app`'s resources (`R.string.*`). This port keeps the loop free of
 * the app module: `:app` supplies a resource-backed adapter, tests can supply a fake, and
 * the loop only sees plain strings.
 */
interface AgentStrings {
    /** "Retrying (n/m): reason" status shown while a stream retry is scheduled. */
    fun retrying(retryNumber: Long, maxRetries: Int, failureReason: String): String

    /** Status shown while the planning pass runs. */
    val planning: String

    /** Status shown while a model on the phone reads the chat, before its first word. */
    val readingChat: String
        get() = "Reading your chat…"
}
