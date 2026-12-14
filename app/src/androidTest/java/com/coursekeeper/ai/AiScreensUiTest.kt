package com.coursekeeper.ai

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.ViewModelStore
import com.coursekeeper.agent.TaskWritePreviewResult
import com.coursekeeper.agent.TaskWriteTools
import com.coursekeeper.data.TaskDraft
import com.coursekeeper.demo.ai.DemoAiBundle
import com.coursekeeper.demo.ai.DemoTaskWriteGateway
import com.coursekeeper.ui.ai.AgentChatScreen
import com.coursekeeper.ui.ai.AiSettingsScreen
import com.coursekeeper.ui.ai.TaskWriteConfirmationDialog
import com.coursekeeper.ui.theme.CourseKeeperTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AiScreensUiTest {
    @get:Rule val compose = createComposeRule()
    private val viewModels = ViewModelStore()

    @After fun clearViewModels() = compose.runOnIdle { viewModels.clear() }

    @Test fun consentGatesProbesAndBothResultsAreRequiredToEnableAi() {
        val demo = DemoAiBundle()
        val probes = CountingProbes(demo.probePort)
        val model = AiSettingsViewModel(demo.configPort, demo.credentialPort, probes)
        showSettings(model)
        scrollTo("Base URL")
        compose.onNodeWithText("Base URL").performTextInput(BASE_URL)
        scrollTo("model（模型名称）")
        compose.onNodeWithText("model（模型名称）").performTextInput("ui-model")
        scrollTo("保存配置")
        compose.onNodeWithText("保存配置").performClick()
        scrollTo("API Key")
        compose.onNodeWithText("API Key").performTextInput(SYNTHETIC_KEY)
        scrollTo("保存 / 替换密钥")
        compose.onNodeWithText("保存 / 替换密钥").performClick()
        compose.runOnIdle {
            assertTrue(model.currentKeyDraftForField().isEmpty())
            assertEquals(0, probes.connections + probes.tools)
        }
        compose.onNodeWithText(SYNTHETIC_KEY, substring = true, useUnmergedTree = true).assertDoesNotExist()

        scrollTo("开始连接测试")
        compose.onNodeWithText("开始连接测试").performClick()
        compose.onNodeWithText("数据接收方与费用告知").assertIsDisplayed()
        compose.onNode(hasText("目标域名：model.example") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNode(hasText(ENDPOINT) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNodeWithText("暂不同意").performClick()
        compose.onNodeWithText("数据接收方与费用告知").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, probes.connections + probes.tools) }

        scrollTo("开始连接测试")
        compose.onNodeWithText("开始连接测试").performClick()
        compose.onNodeWithText("同意并继续测试").performClick()
        scrollTo("演示连接通过")
        compose.onNodeWithText("演示连接通过").assertIsDisplayed()
        val toggle = SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)
        scrollTo("AI 总开关与状态")
        compose.onNode(toggle).assertIsOff().assertIsNotEnabled()
        scrollTo("开始工具能力测试")
        compose.onNodeWithText("开始工具能力测试").performClick()
        scrollTo("演示工具能力通过")
        compose.onNodeWithText("演示工具能力通过").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, probes.connections)
            assertEquals(1, probes.tools)
        }
        scrollTo("AI 总开关与状态")
        compose.onNode(toggle).assertIsEnabled().performClick().assertIsOn()
        compose.onNodeWithText("进入 AI 对话").assertIsDisplayed()
    }

    @Test fun verifiedRevisionAndCustomRecoveryErrorAreShown() {
        val demo = DemoAiBundle()
        val snapshots = MutableStateFlow(AiConfigSnapshot(
            revision = 5, baseUrl = BASE_URL, normalizedEndpoint = ENDPOINT, targetHost = "model.example",
            modelName = "ui-model", saveMode = ApiKeySaveMode.ENCRYPTED_PERSISTENT,
            credentialStatus = CredentialStatus.ENCRYPTED_SAVED, consentedEndpoint = ENDPOINT,
            lastVerifiedConnectionRevision = 5, lastVerifiedToolsRevision = 5,
        ))
        val config = object : AiConfigPort by demo.configPort {
            override val config = snapshots
        }
        showSettings(AiSettingsViewModel(config, demo.credentialPort, demo.probePort))
        scrollTo("当前配置已通过验证")
        compose.onAllNodesWithText("当前配置已通过验证").assertCountEquals(2)
        compose.onNodeWithText("未测试").assertDoesNotExist()

        val recoveryMessage = "测试恢复提示：请重新填写本机密钥"
        compose.runOnIdle {
            snapshots.value = snapshots.value.copy(
                revision = 6, credentialStatus = CredentialStatus.RECOVERY_FAILED,
                lastVerifiedConnectionRevision = null, lastVerifiedToolsRevision = null,
                recoveryErrorMessage = recoveryMessage,
            )
        }
        scrollTo(recoveryMessage)
        compose.onNodeWithText(recoveryMessage).assertIsDisplayed()
    }

    @Test fun updatePreviewHighlightsClearedDueDateAndDisablesSubmittingActions() {
        val gateway = DemoTaskWriteGateway()
        val tools = TaskWriteTools(gateway, newToken = { SYNTHETIC_TOKEN })
        val preview = runBlocking {
            val task = gateway.snapshot().tasks.first()
            tools.previewUpdate(task.id, task.version, TaskDraft(task.title, task.type, dueAt = null, courseId = task.courseId))
                as TaskWritePreviewResult.Ready
        }
        val handle = PendingConfirmationHandle(preview.preview, "ui-test-session", 1)
        val state = MutableStateFlow<TaskWriteConfirmationUiState>(
            TaskWriteConfirmationUiState.AwaitingUser(handle, "清空任务截止时间"),
        )
        compose.setContent {
            val current by state.collectAsState()
            CourseKeeperTheme { TaskWriteConfirmationDialog(current, onConfirm = {}, onCancel = {}, onDismissResult = {}) }
        }
        compose.onNodeWithText("将清空").assertIsDisplayed()
        compose.onNodeWithText("已登记的提醒将取消", substring = true).assertIsDisplayed()
        compose.onNodeWithText("确认写入").assertIsEnabled()
        compose.onNodeWithText("取消").assertIsEnabled()
        compose.onNodeWithText(SYNTHETIC_TOKEN, substring = true, useUnmergedTree = true).assertDoesNotExist()

        compose.runOnIdle { state.value = TaskWriteConfirmationUiState.Submitting(handle) }
        compose.onNodeWithText("正在提交…").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("取消").assertIsNotEnabled()
        compose.onNodeWithText(SYNTHETIC_TOKEN, substring = true, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun disabledChatShowsSettingsEntryAndEnabledChatShowsStatusHint() {
        val demo = DemoAiBundle()
        val sessions = MutableStateFlow(AgentSessionState("ui-test-session", 1, enabled = false))
        val session = object : AgentSessionPort by demo.sessionPort {
            override val state = sessions
        }
        val model = AgentChatViewModel(session, TaskWriteConfirmationController(demo.confirmationPort))
        compose.runOnIdle { viewModels.put("chat", model) }
        compose.setContent {
            CourseKeeperTheme {
                AgentChatScreen(model, isDemoMode = false, onBack = {}, onOpenSettings = {}, onQuickDisableAi = {})
            }
        }
        compose.onNodeWithText("AI 已关闭").assertIsDisplayed()
        compose.onNodeWithText("前往配置").assertIsDisplayed()
        val hint = "较早的对话已省略"
        compose.runOnIdle { sessions.value = sessions.value.copy(enabled = true, statusHint = hint) }
        compose.onNodeWithText(hint).assertIsDisplayed()
        compose.onNodeWithText("输入消息").assertIsDisplayed()
    }

    private fun showSettings(model: AiSettingsViewModel) {
        compose.runOnIdle { viewModels.put("settings", model) }
        compose.setContent {
            CourseKeeperTheme { AiSettingsScreen(model, isDemoMode = false, onBack = {}, onOpenChat = {}) }
        }
    }

    private fun scrollTo(text: String) {
        // 真机输入法聚焦时输入框也会暴露 ScrollBy，必须限定到纵向滚动容器，否则命中 2 个节点。
        compose.onNode(
            hasScrollAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange),
        ).performScrollToNode(hasText(text))
    }

    private class CountingProbes(private val delegate: AiProbePort) : AiProbePort {
        var connections = 0
            private set
        var tools = 0
            private set

        override suspend fun testConnection(configRevision: Long): AiProbeResult {
            connections++
            return delegate.testConnection(configRevision)
        }

        override suspend fun testToolCalling(configRevision: Long): AiProbeResult {
            tools++
            return delegate.testToolCalling(configRevision)
        }
    }

    private companion object {
        const val BASE_URL = "https://model.example/v1"
        const val ENDPOINT = "$BASE_URL/chat/completions"
        const val SYNTHETIC_KEY = "synthetic-ui-key-123456"
        const val SYNTHETIC_TOKEN = "synthetic-ui-confirmation-token"
    }
}
