package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.MoneyBag02
import me.rerere.rikkahub.data.codex.CodexAccountRepository
import me.rerere.rikkahub.utils.SimpleCache
import me.rerere.rikkahub.utils.toDp
import org.koin.compose.koinInject
import java.util.concurrent.TimeUnit

private val cache = SimpleCache.builder<String, String>()
    .expireAfterWrite(2, TimeUnit.MINUTES)
    .build()

@Composable
fun ProviderBalanceText(
    providerSetting: ProviderSetting,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified
) {
    if (providerSetting is ProviderSetting.Codex) {
        // The Codex provider has plan-quota windows instead of a money balance; show them in
        // the same header slot the balance occupies for OpenAI-compatible providers.
        CodexProviderUsageText(modifier = modifier, style = style, color = color)
        return
    }
    if (
        !providerSetting.balanceOption.enabled ||
        (providerSetting !is ProviderSetting.OpenAI &&
            providerSetting !is ProviderSetting.Claude &&
            providerSetting !is ProviderSetting.Google)
    ) {
        // Balance option is disabled, or the provider shape has no balance fetcher.
        // Claude/Google joined the OpenAI shape: the settings editor already
        // offered the option for all three, so the narrow readout left a dead control.
        return
    }

    val providerManager = koinInject<ProviderManager>()

    val value = produceState(initialValue = "~", key1 = providerSetting.id, key2 = providerSetting.balanceOption) {
        // Check cache first
        val cachedBalance = cache.getIfPresent("${providerSetting.id},${providerSetting.balanceOption.hashCode()}")
        if (cachedBalance != null) {
            value = cachedBalance
        } else {
            // Fetch balance from API
            runCatching {
                val balance = providerManager.getProviderByType(providerSetting).getBalance(providerSetting)
                // Cache the result
                cache.put("${providerSetting.id},${providerSetting.balanceOption.hashCode()}", balance)
                value = balance
            }.onFailure {
                // Handle error
                val errorMsg = "Error: ${it.message}"
                // Don't cache error messages
                value = errorMsg
            }
        }
    }

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = HugeIcons.MoneyBag02,
            contentDescription = null,
            modifier = Modifier.size(style.fontSize.toDp()),
            tint = color.takeOrElse { LocalContentColor.current }
        )
        Text(
            text = value.value,
            style = style,
            maxLines = 1,
            color = color
        )
    }
}

@Composable
private fun CodexProviderUsageText(
    modifier: Modifier,
    style: TextStyle,
    color: Color,
) {
    val repository = koinInject<CodexAccountRepository>()
    val accounts by repository.accounts.collectAsStateWithLifecycle()
    val text = codexUsageCompactText(codexUsageSnapshot(accounts), codexWindowShortLabels())
        ?: return

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = HugeIcons.Clock02,
            contentDescription = null,
            modifier = Modifier.size(style.fontSize.toDp()),
            tint = color.takeOrElse { LocalContentColor.current }
        )
        Text(
            text = text,
            style = style,
            maxLines = 1,
            color = color
        )
    }
}
