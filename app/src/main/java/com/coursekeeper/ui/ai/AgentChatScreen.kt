package com.coursekeeper.ui.ai

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.coursekeeper.ai.*
import com.coursekeeper.ui.components.*
import com.coursekeeper.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentChatScreen(
    viewModel: AgentChatViewModel,
    isDemoMode: Boolean,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onQuickDisableAi: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val session = state.session
    var prompt by remember(viewModel, session.sessionId) { mutableStateOf("") }
    val listState = rememberLazyListState()
    val submitting = state.confirmation is TaskWriteConfirmationUiState.Submitting
    val running = session.phase in setOf(AgentRunPhase.WAITING_MODEL, AgentRunPhase.RUNNING_TOOLS, AgentRunPhase.COMMITTING) || submitting
    val canSend = session.enabled && !running && session.pendingConfirmation == null && session.phase != AgentRunPhase.AWAITING_CONFIRMATION
    BackHandler(onBack = onBack)
    LaunchedEffect(session.messages.size, session.sessionId) {
        if (session.messages.isNotEmpty()) listState.animateScrollToItem(session.messages.lastIndex)
    }

    Scaffold(
        modifier = modifier.fillMaxSize(), containerColor = KeeperBackground,
        topBar = {
            TopAppBar(title = { Text("AI 对话", fontSize = 18.sp) },
                navigationIcon = { TextButton(onClick = onBack, contentPadding = PaddingValues(6.dp)) { Text("返回", fontSize = 12.sp) } },
                actions = {
                    TextButton(onClick = { viewModel.startNewSession() }, enabled = !submitting, contentPadding = PaddingValues(6.dp)) { Text("新会话", fontSize = 12.sp) }
                    TextButton(onClick = onOpenSettings, contentPadding = PaddingValues(6.dp)) { Text("配置", fontSize = 12.sp) }
                    TextButton(onClick = onQuickDisableAi, enabled = session.enabled, contentPadding = PaddingValues(6.dp)) { Text("关闭 AI", fontSize = 12.sp) }
                })
        },
    ) { padding ->
        // 输入栏和列表共同避让键盘与导航栏，输入草稿仅在本页内存中保存。
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().navigationBarsPadding()) {
            if (!session.enabled) {
                KeeperCard(Modifier.padding(18.dp)) {
                    EmptyState("AI 已关闭", "关闭 AI 不影响首页、课表、任务和统计四个基础页面。", "前往配置", onOpenSettings)
                }
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState,
                    contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(session.messages, key = { it.id }) { message ->
                        KeeperCard {
                            Text(when (message.role) {
                                AgentMessageRole.USER -> "你"
                                AgentMessageRole.ASSISTANT -> "AI 助手"
                                AgentMessageRole.SYSTEM_NOTICE -> "操作回执"
                            }, color = if (message.role == AgentMessageRole.USER) KeeperBlue else KeeperMuted,
                                fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            Text(message.content, color = if (message.errorCode != null) MaterialTheme.colorScheme.error else KeeperInk)
                            message.toolTraces.forEach { trace -> Text("${trace.toolName} · ${trace.statusLabel}", color = KeeperMuted, fontSize = 12.sp) }
                            if (message.usage != null || message.usageMissingHint) Text(
                                if (message.usageMissingHint) "服务商未返回 token 用量" else aiUsageLabel(message.usage),
                                color = KeeperMuted, fontSize = 11.sp)
                            if (message.canRetry && message.id == session.messages.lastOrNull()?.id) {
                                OutlinedButton(onClick = { viewModel.retryLastPrompt() }, enabled = canSend && session.phase == AgentRunPhase.FAILED) { Text("重试") }
                            }
                        }
                    }
                    if (session.messages.isEmpty()) item {
                        EmptyState("开始一段对话", "可查询课程与待办；写入任务前会先展示确认预览。")
                    }
                    if (isDemoMode) item {
                        AiDemoNotice()
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("今天有什么课", "查看待办", "新建任务", "清空截止", "完成任务", "下周三的课", "模拟限流").forEach { example ->
                                SuggestionChip(onClick = { viewModel.send(example) }, label = { Text(example, fontSize = 12.sp) }, enabled = canSend)
                            }
                        }
                    }
                }
                if (running) Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(when {
                        submitting || session.phase == AgentRunPhase.COMMITTING -> "正在提交，请等待实际结果…"
                        session.phase == AgentRunPhase.RUNNING_TOOLS -> "正在处理工具请求…"
                        else -> "正在等待模型回复…"
                    }, modifier = Modifier.weight(1f), color = KeeperBlue, fontSize = 12.sp)
                    TextButton(onClick = { viewModel.stop() }, enabled = !submitting && session.phase != AgentRunPhase.COMMITTING) { Text("停止") }
                }
                if (session.phase == AgentRunPhase.CLARIFYING) Text("请补充具体日期或目标任务，再继续对话。", color = KeeperMuted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 18.dp))
                session.statusHint?.takeIf { it.isNotBlank() }?.let { hint ->
                    Text(hint, color = KeeperMuted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 18.dp))
                }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 18.dp)) }
                Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = prompt, onValueChange = { prompt = it }, label = { Text("输入消息") },
                        modifier = Modifier.weight(1f), maxLines = 4, enabled = canSend)
                    Button(onClick = { if (viewModel.send(prompt) != null) prompt = "" }, enabled = canSend && prompt.isNotBlank()) { Text("发送") }
                }
            }
        }
    }
    if (state.confirmation !is TaskWriteConfirmationUiState.Idle) TaskWriteConfirmationDialog(
        state = state.confirmation, onConfirm = { viewModel.confirmPendingWrite() },
        onCancel = { viewModel.cancelPendingWrite() }, onDismissResult = viewModel::dismissConfirmationResult,
    )
}
