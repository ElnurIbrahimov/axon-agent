package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider

/**
 * A provider whose models run inside this app, on the phone (LiteRT, llama.cpp). Its engine keeps
 * one chat's prompt in memory, and reading a long prompt again takes minutes there, so side calls
 * are kept off it. AICore is the system's own service with its own runtime and is not counted.
 */
fun ProviderSetting.isOnDevice(): Boolean =
    this is ProviderSetting.LiteRtLocal || this is ProviderSetting.LlamaCppLocal

/**
 * A model served from this phone or his own network: the app's engines, or an OpenAI-compatible server
 * (llama.cpp's server, LM Studio, Ollama) at a private, loopback or local-name address. Their chat
 * templates are the strict ones: some refuse two user turns in a row (see [mergedForRoles]).
 *
 * The address decides, not what serves it: a gateway on his network that forwards to a cloud model
 * (LiteLLM, one-api) counts as local too, so its requests get the merged turns. The merge is the same
 * on every request, so its prompt cache still holds from one turn to the next.
 */
internal fun ProviderSetting.runsLocally(): Boolean =
    isOnDevice() || (this as? ProviderSetting.OpenAI)?.baseUrl?.let { me.rerere.rikkahub.data.sync.isLanSyncHost(it) } == true

/** Whether this model runs on one of the app's on-device engines. */
internal fun Model.isOnDevice(settings: Settings): Boolean =
    findProvider(settings.providers)?.isOnDevice() == true

/**
 * The model an optional helper (the planning pass, the reflection) runs on: the fast model, else
 * [fallback]. Null when its provider is missing or off, or when it runs on the phone: the helper is
 * skipped then, since it would push the chat out of the engine and make the owner wait twice.
 */
internal fun optionalHelperModel(settings: Settings, fallback: Model?): Pair<Model, ProviderSetting>? {
    val model = settings.findModelById(settings.fastModelId) ?: fallback ?: return null
    val provider = model.findProvider(settings.providers) ?: return null
    if (!provider.enabled || provider.isOnDevice()) return null
    return model to provider
}

/**
 * A helper call that was not made because the on-device engine it would run on holds a chat (see
 * [OnDeviceChats]). Callers handle it like any other failed helper call.
 */
class OnDeviceModelBusyException(source: String) : IllegalStateException(
    "The on-device model is holding a chat, so this $source call did not run on it. " +
        "Pick a model that is not on the phone for it in Settings.",
)

/**
 * Whether the on-device engine behind a provider holds a chat: one generating, or one whose prompt
 * it keeps for the next turn. Read from the app's runtimes; a test replaces [held].
 */
internal object OnDeviceChats {
    @Volatile
    var held: (ProviderSetting) -> Boolean = ::runtimeHoldsChat
}

private fun runtimeHoldsChat(provider: ProviderSetting): Boolean {
    val koin = org.koin.core.context.GlobalContext.getOrNull() ?: return false
    return when (provider) {
        is ProviderSetting.LlamaCppLocal -> koin.getOrNull<me.rerere.llamacpp.LlamaCppRuntime>()?.holdsChat() == true
        is ProviderSetting.LiteRtLocal -> koin.getOrNull<me.rerere.locallm.litert.LiteRtRuntime>()?.holdsChat() == true
        else -> false
    }
}
