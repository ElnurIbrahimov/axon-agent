package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import me.rerere.ai.provider.BalanceOption
import me.rerere.ai.provider.ProviderSetting
import me.rerere.common.http.isJsonExprValid
import me.rerere.rikkahub.R
import androidx.compose.foundation.layout.padding
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.data.datastore.DEFAULT_PROVIDERS
import me.rerere.rikkahub.ui.theme.JetbrainsMono

private val ApiPathRegex = Regex("""^/[^ \t\n\r]*$""")

@Composable
fun SettingProviderBalanceOption(
    provider: ProviderSetting,
    balanceOption: BalanceOption,
    modifier: Modifier = Modifier,
    onEdit: (BalanceOption) -> Unit,
) {
    // A switch row like every other setting; the two lookup fields only matter once it is on.
    AppCardGroup(modifier = modifier.fillMaxWidth()) {
        row(
            title = R.string.setting_provider_page_balance_info,
            subtitle = R.string.setting_provider_balance_hint,
            checked = balanceOption.enabled,
            onCheckedChange = { onEdit(balanceOption.copy(enabled = it)) },
        )
        if (balanceOption.enabled) {
            item(
                headlineContent = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(vertical = 4.dp)) {
                        AppTextField(
                            value = balanceOption.apiPath,
                            onValueChange = { onEdit(balanceOption.copy(apiPath = it)) },
                            labelText = stringResource(R.string.setting_provider_page_balance_api_path),
                            // The fetcher accepts absolute URLs (startsWith("http"));
                            // the editor used to paint that supported shape as an error, and users
                            // deleted working cross-host values.
                            isError = !(balanceOption.apiPath.matches(ApiPathRegex) || balanceOption.apiPath.startsWith("http")),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        AppTextField(
                            value = balanceOption.resultPath,
                            onValueChange = { onEdit(balanceOption.copy(resultPath = it)) },
                            labelText = stringResource(R.string.setting_provider_page_balance_json_key),
                            isError = !isJsonExprValid(balanceOption.resultPath),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = JetbrainsMono)
                        )
                        AppQuietButton(
                            onClick = {
                                val defaultProvider = DEFAULT_PROVIDERS.find { it.id == provider.id }
                                if (defaultProvider != null) {
                                    onEdit(defaultProvider.balanceOption.copy(enabled = true))
                                } else {
                                    onEdit(BalanceOption(enabled = true))
                                }
                            }
                        ) {
                            Text(stringResource(R.string.accessibility_reset))
                        }
                    }
                },
            )
        }
    }
}
