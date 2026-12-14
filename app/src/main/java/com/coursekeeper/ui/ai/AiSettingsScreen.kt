package com.coursekeeper.ui.ai

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.coursekeeper.ai.*
import com.coursekeeper.ui.components.*
import com.coursekeeper.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiSettingsScreen(
    viewModel: AiSettingsViewModel,
    isDemoMode: Boolean,
    onBack: () -> Unit,
    onOpenChat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    var showKey by remember(viewModel) { mutableStateOf(false) }
    val endpoint = remember(state.draft.baseUrl) { normalizeAiBaseUrl(state.draft.baseUrl) }
    // 计数变化驱动输入框刷新；明文不进入可恢复状态，也不另存 Compose 草稿。
    val keyDraft = state.keyDraftRevision.let { viewModel.currentKeyDraftForField() }
    LaunchedEffect(state.hasKeyDraft, state.config.normalizedEndpoint) { if (!state.hasKeyDraft) showKey = false }
    BackHandler(onBack = onBack)

    Scaffold(
        modifier = modifier.fillMaxSize(), containerColor = KeeperBackground,
        topBar = {
            TopAppBar(title = { Text("AI 助手配置（BYOK）", fontSize = 18.sp) },
                navigationIcon = { TextButton(onClick = onBack) { Text("返回") } })
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().navigationBarsPadding(),
            contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (isDemoMode) item { AiDemoNotice() }
            item {
                KeeperCard {
                    SectionTitle("AI 总开关与状态")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (state.config.enabled) "AI 已开启" else "AI 已关闭", modifier = Modifier.weight(1f), color = KeeperInk)
                        Switch(checked = state.config.enabled, onCheckedChange = { viewModel.setEnabled(it) },
                            enabled = state.config.enabled || (state.config.isCurrentRevisionVerifiedForAgent && !state.saving))
                    }
                    Text(if (state.config.isCurrentRevisionVerifiedForAgent) "当前配置的连接与工具能力均已验证。"
                        else "开启前，请保存配置和密钥、确认数据接收方，并通过当前配置的连接与工具能力测试。",
                        color = KeeperMuted, fontSize = 12.sp)
                    if (state.config.enabled) Button(onClick = onOpenChat, modifier = Modifier.fillMaxWidth()) { Text("进入 AI 对话") }
                }
            }
            item {
                KeeperCard {
                    SectionTitle("模型服务配置")
                    Text("协议：${state.draft.protocol.label}", color = KeeperMuted, fontSize = 12.sp)
                    OutlinedTextField(value = state.draft.baseUrl, onValueChange = viewModel::setBaseUrl,
                        label = { Text("Base URL") }, placeholder = { Text("https://api.deepseek.com") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        isError = state.draft.baseUrl.isNotBlank() && endpoint.isFailure)
                    val parsedEndpoint = endpoint.getOrNull()
                    if (parsedEndpoint != null) {
                        Text("目标域名：${parsedEndpoint.targetHost}", color = KeeperBlue, fontSize = 12.sp)
                        Text("请求端点：${parsedEndpoint.normalizedEndpoint}", color = KeeperMuted, fontSize = 12.sp)
                    } else if (state.draft.baseUrl.isNotBlank()) {
                        Text(endpoint.exceptionOrNull()?.message ?: "请输入有效的 HTTPS 地址",
                            color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    }
                    OutlinedTextField(value = state.draft.modelName, onValueChange = viewModel::setModelName,
                        label = { Text("model（模型名称）") }, placeholder = { Text("deepseek-flash") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    Text("密钥保存方式", color = KeeperInk)
                    ApiKeySaveMode.entries.forEach { mode ->
                        Row(Modifier.fillMaxWidth().selectable(selected = state.draft.saveMode == mode,
                            onClick = { viewModel.setSaveMode(mode) }, role = Role.RadioButton),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = state.draft.saveMode == mode, onClick = null)
                            Text(mode.label, fontSize = 13.sp, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                    Button(onClick = { focusManager.clearFocus(); viewModel.saveConfig() }, enabled = !state.saving) { Text("保存配置") }
                    Text("仅保存配置，不自动发起网络测试", color = KeeperMuted, fontSize = 12.sp)
                }
            }
            item {
                KeeperCard {
                    SectionTitle("API Key 管理")
                    Text(when (state.config.credentialStatus) {
                        CredentialStatus.MISSING -> "尚未保存密钥"
                        CredentialStatus.SESSION_ONLY -> "密钥仅在本次运行中可用"
                        CredentialStatus.ENCRYPTED_SAVED -> if (isDemoMode) "已模拟加密保存（仅保留在演示内存中）" else "密钥已加密保存在本机"
                        CredentialStatus.RECOVERY_FAILED -> state.config.recoveryErrorMessage?.takeIf { it.isNotBlank() }
                            ?: "密钥恢复失败，请重新填写。课程与任务数据完好。"
                    }, color = if (state.config.credentialStatus == CredentialStatus.RECOVERY_FAILED) AiWarning else KeeperMuted,
                        fontSize = 13.sp)
                    state.maskedKeyHint?.let { Text("已保存密钥：$it", color = KeeperMuted, fontSize = 12.sp) }
                    OutlinedTextField(value = keyDraft, onValueChange = viewModel::onKeyDraftChanged,
                        label = { Text("API Key") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = { TextButton(onClick = { showKey = !showKey }) { Text(if (showKey) "隐藏" else "显示") } })
                    state.keyDraftNotice?.let { Text(it, color = KeeperMuted, fontSize = 12.sp) }
                    Button(onClick = { showKey = false; focusManager.clearFocus(); viewModel.saveKey() }, enabled = !state.saving && state.hasKeyDraft) { Text("保存 / 替换密钥") }
                    OutlinedButton(onClick = { showKey = false; focusManager.clearFocus(); viewModel.clearKey() }, enabled = !state.saving) { Text("清除本机密钥") }
                    Text("清除本机密钥不等于撤销服务商密钥。", color = KeeperMuted, fontSize = 12.sp)
                }
            }
            item {
                KeeperCard {
                    SectionTitle("连接与工具能力测试")
                    Text("测试使用虚构数据，可能由服务商计费。连接通过不等于工具可用。", color = KeeperMuted, fontSize = 12.sp)
                    ProbeSection("连接测试", state.connectionProbe,
                        verifiedForCurrentRevision = state.config.isConnectionVerifiedForCurrentRevision,
                        onTest = { viewModel.requestProbe(AiProbeKind.CONNECTION) },
                        onCancel = { viewModel.cancelProbe(AiProbeKind.CONNECTION) })
                    HorizontalDivider()
                    ProbeSection("工具能力测试", state.toolProbe,
                        verifiedForCurrentRevision = state.config.isToolsVerifiedForCurrentRevision,
                        onTest = { viewModel.requestProbe(AiProbeKind.TOOL_CALLING) },
                        onCancel = { viewModel.cancelProbe(AiProbeKind.TOOL_CALLING) })
                }
            }
            state.error?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
            state.message?.let { message -> item { Text(message, color = KeeperMuted, fontSize = 12.sp) } }
        }
    }
    state.consentEndpoint?.let { consentEndpoint ->
        AlertDialog(
            onDismissRequest = viewModel::dismissConsent,
            title = { Text("数据接收方与费用告知") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("目标域名：${state.config.targetHost}", color = KeeperBlue)
                    Text(consentEndpoint, fontSize = 12.sp)
                    Text("测试仅发送虚构提示词、虚构任务字段与工具定义。使用对话时，仅发送对话文本、必要历史及当前请求所需的课程名称、时间、任务标题与状态等字段。")
                    Text("不发送学校密码、验证码、Cookie 或完整数据库。")
                    Text("费用由你选择的服务商计收；测试和重试也可能计费。更改接口地址后需重新确认。", color = AiWarning)
                }
            },
            confirmButton = { TextButton(onClick = { viewModel.confirmConsentAndContinue() }) { Text("同意并继续测试") } },
            dismissButton = { TextButton(onClick = viewModel::dismissConsent) { Text("暂不同意") } },
        )
    }
}

@Composable
private fun ProbeSection(
    title: String,
    state: ProbeSlotState,
    verifiedForCurrentRevision: Boolean,
    onTest: () -> Unit,
    onCancel: () -> Unit,
) {
    Text(title, color = KeeperInk)
    when (state) {
        ProbeSlotState.Idle -> if (verifiedForCurrentRevision) {
            Text("当前配置已通过验证", color = KeeperBlue, fontSize = 13.sp)
        } else {
            Text("未测试", color = KeeperMuted, fontSize = 12.sp)
        }
        ProbeSlotState.Running -> { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()); Text("测试运行中…", fontSize = 12.sp) }
        is ProbeSlotState.Passed -> {
            Text("已通过 · ${state.result.latencyMs} ms", color = KeeperBlue, fontSize = 13.sp)
            Text(state.result.summary, fontSize = 12.sp)
            Text(aiUsageLabel(state.result.usage), color = KeeperMuted, fontSize = 12.sp)
        }
        is ProbeSlotState.Failed -> Text(state.result.userMessage, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
        ProbeSlotState.Cancelled -> Text("测试已取消", color = KeeperMuted, fontSize = 12.sp)
        ProbeSlotState.Stale -> Text("配置已变更，请重新测试", color = AiWarning, fontSize = 12.sp)
    }
    if (state is ProbeSlotState.Running) OutlinedButton(onClick = onCancel) { Text("取消") }
    else OutlinedButton(onClick = onTest) { Text("开始$title") }
}

internal val AiWarning = Color(0xFFB5471C)

@Composable
internal fun AiDemoNotice() {
    Text("本地演示联调模式：不发起真实网络请求，不改动真实课表与任务。", color = KeeperBlue, fontSize = 12.sp,
        modifier = Modifier.fillMaxWidth().background(Color(0xFFEAF0FF), RoundedCornerShape(12.dp)).padding(14.dp))
}

internal fun aiUsageLabel(usage: TokenUsage?): String =
    if (usage == null || !usage.isAvailable) "服务商未返回 token 用量"
    else "token 用量：输入 ${usage.promptTokens ?: "未提供"} · 输出 ${usage.completionTokens ?: "未提供"} · 合计 ${usage.totalTokens ?: "未提供"}"
