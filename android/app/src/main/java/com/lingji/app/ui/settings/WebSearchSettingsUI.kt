package com.lingji.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lingji.agent.search.DeepSeekWebSearch
import com.lingji.app.R
import com.lingji.app.domain.model.AISettings
import com.lingji.app.domain.model.APIProvider
import com.lingji.app.domain.model.ModelConfig
import com.lingji.app.domain.model.displayName
import com.lingji.app.ui.components.SettingsOutlinedTextField

/**
 * 设置页「搜索工具」分组内容。
 *
 * 交互约束来自需求本身：开启前必须让 DeepSeek API Key 通过一次连接测试，
 * 因此这里不直接信任开关的点击结果 —— 点开后由 ViewModel 跑校验+测试，
 * 失败时把 `checked` 保持为 false（[enabled] 仍读自设置状态），并回显失败原因。
 *
 * 状态归属：本卡片只有「输入框内容 / 测试进行中 / 最近一次结果」是纯 UI 态，
 * 用 `remember` 放在这里；真正的开关与 Key 由 ViewModel 写进 SharedPreferences，
 * Key 复用哪条模型配置则由 [modelConfigs] 现场判断，避免两处各存一份。
 */
@Composable
fun WebSearchSettingsContent(
    settings: AISettings,
    modelConfigs: List<ModelConfig>,
    enabled: Boolean,
    onSetEnabled: (enabled: Boolean, userInputKey: String, onResult: (Boolean, String) -> Unit) -> Unit,
    onTest: (userInputKey: String, onResult: (Boolean, String) -> Unit) -> Unit,
    modifier: Modifier = Modifier
) {
    var apiKeyInput by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var messageIsError by remember { mutableStateOf(false) }

    // 已有可用的 DeepSeek 模型配置 → 直接复用它的 Key（需求：不重复输入）
    val reusable = modelConfigs.firstOrNull {
        it.provider == APIProvider.DEEPSEEK && it.apiKey.isNotBlank()
    }

    Text(
        text = stringResource(R.string.web_search_description),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
        modifier = Modifier.padding(bottom = 4.dp)
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.web_search_enable),
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                text = if (reusable != null) {
                    stringResource(R.string.web_search_key_reuse, reusable.displayName)
                } else {
                    stringResource(R.string.web_search_key_missing)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Switch(
            enabled = !testing,
            checked = enabled,
            onCheckedChange = { want ->
                onSetEnabled(want, apiKeyInput) { ok, text ->
                    testing = false
                    messageIsError = !ok
                    message = text
                }
                testing = want
            }
        )
    }

    if (reusable == null) {
        SettingsOutlinedTextField(
            value = apiKeyInput,
            onValueChange = { apiKeyInput = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            label = { Text(stringResource(R.string.web_search_api_key_label)) },
            placeholder = { Text(stringResource(R.string.web_search_api_key_placeholder)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation()
        )
        OutlinedButton(
            onClick = {
                onTest(apiKeyInput) { ok, text ->
                    testing = false
                    messageIsError = !ok
                    message = text
                }
                testing = true
            },
            enabled = !testing && (apiKeyInput.isNotBlank() || settings.webSearchApiKey.isNotBlank()),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
        ) {
            Text(
                text = if (testing) {
                    stringResource(R.string.web_search_testing)
                } else {
                    stringResource(R.string.web_search_test_connection)
                }
            )
        }
    }

    if (message.isNotEmpty()) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = if (messageIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 8.dp)
        )
    }

    if (enabled) {
        // 展示本次对话实际会走哪条搜索路径：DeepSeek 白名单模型由服务端联网，其余由灵记代跑。
        val mode = DeepSeekWebSearch.resolveModeForRun(
            providerId = settings.provider.name,
            modelName = settings.modelName,
            enabled = true,
            webSearchApiKey = settings.webSearchApiKey,
            primaryApiKey = settings.apiKey
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = DeepSeekWebSearch.describeMode(mode),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.web_search_mode_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            )
        }
    }
}
