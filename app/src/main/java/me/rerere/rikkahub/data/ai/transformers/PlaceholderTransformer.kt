package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Assistant
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.Temporal
import java.util.Locale
import java.util.TimeZone

data class PlaceholderCtx(
    val context: Context,
    val settingsStore: SettingsStore,
    val model: Model,
    val assistant: Assistant,
)

interface PlaceholderProvider {
    val placeholders: Map<String, PlaceholderInfo>
}

data class PlaceholderInfo(
    val displayName: @Composable () -> Unit,
    val resolver: (PlaceholderCtx) -> String,
    /**
     * Wire-up round - true for values that churn between requests (battery level, date).
     * With the cache-friendly toggle on they are NOT substituted in place; the value is
     * recorded into TransformerContext.volatilePlaceholderValues and rendered in the
     * per-turn volatile block instead, so the stable prompt prefix never changes.
     */
    val volatile: Boolean = false,
)

class PlaceholderBuilder {
    private val placeholders = mutableMapOf<String, PlaceholderInfo>()

    fun placeholder(
        key: String,
        displayName: @Composable () -> Unit,
        // NOTE: volatile sits BEFORE resolver so existing trailing-lambda callsites keep
        // binding to resolver untouched.
        volatile: Boolean = false,
        resolver: (PlaceholderCtx) -> String,
    ) {
        placeholders[key] = PlaceholderInfo(
            displayName = displayName,
            resolver = resolver,
            volatile = volatile,
        )
    }

    fun build(): Map<String, PlaceholderInfo> = placeholders.toMap()
}

fun buildPlaceholders(block: PlaceholderBuilder.() -> Unit): Map<String, PlaceholderInfo> {
    return PlaceholderBuilder().apply(block).build()
}

object DefaultPlaceholderProvider : PlaceholderProvider {
    override val placeholders: Map<String, PlaceholderInfo> = buildPlaceholders {
        placeholder("cur_date", { Text(stringResource(R.string.placeholder_current_date)) }, volatile = true) {
            LocalDate.now().toDateString()
        }

        placeholder("model_id", { Text(stringResource(R.string.placeholder_model_id)) }) {
            it.model.modelId
        }

        placeholder("model_name", { Text(stringResource(R.string.placeholder_model_name)) }) {
            it.model.displayName
        }

        placeholder("locale", { Text(stringResource(R.string.placeholder_locale)) }) {
            Locale.getDefault().displayName
        }

        placeholder("timezone", { Text(stringResource(R.string.placeholder_timezone)) }) {
            TimeZone.getDefault().displayName
        }

        placeholder("system_version", { Text(stringResource(R.string.placeholder_system_version)) }) {
            "Android SDK v${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})"
        }

        placeholder("device_info", { Text(stringResource(R.string.placeholder_device_info)) }) {
            "${Build.BRAND} ${Build.MODEL}"
        }

        placeholder("battery_level", { Text(stringResource(R.string.placeholder_battery_level)) }, volatile = true) {
            it.context.batteryLevel().toString()
        }

        placeholder("nickname", { Text(stringResource(R.string.placeholder_nickname)) }) {
            it.settingsStore.settingsFlow.value.displaySetting.userNickname.ifBlank { "user" }
        }

        placeholder("char", { Text(stringResource(R.string.placeholder_char)) }) {
            it.assistant.name.ifBlank { "assistant" }
        }

        placeholder("user", { Text(stringResource(R.string.placeholder_user)) }) {
            it.settingsStore.settingsFlow.value.displaySetting.userNickname.ifBlank { "user" }
        }
    }

    private fun Temporal.toDateString() = DateTimeFormatter
        .ofLocalizedDate(FormatStyle.MEDIUM)
        .withLocale(Locale.getDefault())
        .format(this)

    private fun Context.batteryLevel(): Int {
        val batteryManager = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }
}

object PlaceholderTransformer : PlaceholderExpander(blank = emptySet())

/**
 * [PlaceholderTransformer] for a turn someone other than the owner started: the placeholders that
 * describe his phone ({device_info}, {battery_level}, {system_version}) read empty there; the rest
 * ({timezone}, {locale}, {nickname}…) stay as they are. What they type is their text: typed user
 * messages are never expanded there; the app's own synthetic ones (his modes, his lorebook) are.
 */
object OthersPlaceholderTransformer : PlaceholderExpander(
    // Which model he runs is his setup too, like his phone.
    blank = setOf("device_info", "battery_level", "system_version", "model_id", "model_name"),
    expandUserText = false,
)

/** Fills the prompt's placeholders; the keys in [blank] read as empty, and user messages are left as typed unless [expandUserText]. */
open class PlaceholderExpander(
    private val blank: Set<String>,
    private val expandUserText: Boolean = true,
) : InputMessageTransformer, KoinComponent {
    private val defaultProvider = DefaultPlaceholderProvider

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val settingsStore = get<SettingsStore>()
        return messages.map {
            // Only typed text is left alone: the app's own user-role injections (his modes and
            // lorebook entries, PromptInjectionTransformer) are synthetic and still filled in.
            if (!expandUserText && it.role == me.rerere.ai.core.MessageRole.USER && !it.isSynthetic) return@map it
            it.copy(
                parts = it.parts.map { part ->
                    if (part is UIMessagePart.Text) {
                        part.copy(
                            text = replacePlaceholders(text = part.text, ctx = ctx, settingsStore = settingsStore)
                        )
                    } else {
                        part
                    }
                }
            )
        }
    }

    private fun replacePlaceholders(
        text: String,
        ctx: TransformerContext,
        settingsStore: SettingsStore
    ): String {
        var result = text

        val cacheFriendly = ctx.settings.displaySetting.cacheFriendlyPlaceholders
        val sink = ctx.volatilePlaceholderValues
        // Named placeholderCtx (not ctx): the outer TransformerContext is still needed below
        // for the cache-friendly toggle + sink, and shadowing it hid both.
        val placeholderCtx = PlaceholderCtx(
            context = ctx.context,
            settingsStore = settingsStore,
            model = ctx.model,
            assistant = ctx.assistant
        )
        defaultProvider.placeholders.forEach { (key, placeholderInfo) ->
            // Resolved only when this text uses it: every text part of every message, on every
            // step, used to pay for all of them (a battery read, settings reads, date formatting).
            if (!usesPlaceholder(text, key)) return@forEach
            val value = if (key in blank) "" else placeholderInfo.resolver(placeholderCtx)
            if (sink != null && shouldDeferVolatilePlaceholder(placeholderInfo, cacheFriendly, sink)) {
                // Cache-friendly: keep the token in place (constant) and let the value ride
                // the per-turn volatile block instead.
                sink[key] = value
                return@forEach
            }
            result = result
                .replace(oldValue = "{{$key}}", newValue = value, ignoreCase = true)
                .replace(oldValue = "{$key}", newValue = value, ignoreCase = true)
        }

        return result
    }
}

/** True when [text] contains {key} or {{key}} (any case). */
internal fun usesPlaceholder(text: String, key: String): Boolean =
    text.contains("{$key}", ignoreCase = true)

/**
 * Wire-up round - a volatile placeholder is deferred into the sink only when the
 * cache-friendly toggle is on AND a sink exists (the generation loop provides one).
 */
internal fun shouldDeferVolatilePlaceholder(
    info: PlaceholderInfo,
    cacheFriendly: Boolean,
    sink: MutableMap<String, String>?,
): Boolean = info.volatile && cacheFriendly && sink != null
