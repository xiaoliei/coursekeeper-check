package com.coursekeeper.ai

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.lifecycle.ViewModelStore
import com.coursekeeper.demo.ai.DemoAiBundle
import com.coursekeeper.ui.ai.AgentChatScreen
import com.coursekeeper.ui.ai.AiSettingsScreen
import com.coursekeeper.ui.theme.CourseKeeperTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** C 的 R12 真机 UI 验收：收费提示与 usage / 缺失标注。 */
class R08R12UiDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val viewModels = ViewModelStore()

    @After fun clearViewModels() = compose.runOnIdle { viewModels.clear() }

    @Test fun r12ChatDisplaysUsageAndMissingUsageMark() {
        val demo = DemoAiBundle()
        val sessions = MutableStateFlow(AgentSessionState(
            sessionId = "r12-ui-session", configRevision = 1, enabled = true,
            messages = listOf(
                AgentMessage("a", AgentMessageRole.ASSISTANT, "用量回复", usage = TokenUsage(11, 7, 18)),
                AgentMessage("b", AgentMessageRole.ASSISTANT, "无用量回复", usageMissingHint = true),
            ),
        ))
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
        compose.onNodeWithText("token 用量：输入 11 · 输出 7 · 合计 18").assertIsDisplayed()
        compose.onNodeWithText("服务商未返回 token 用量").assertIsDisplayed()
        compose.onNodeWithText("用量回复").assertIsDisplayed()
        compose.onNodeWithText("无用量回复").assertIsDisplayed()
    }

    @Test fun r12ConsentDialogDisclosesCostBeforeAnyProbe() {
        val demo = DemoAiBundle()
        val probes = CountingProbes(demo.probePort)
        val model = AiSettingsViewModel(demo.configPort, demo.credentialPort, probes)
        compose.runOnIdle { viewModels.put("settings", model) }
        compose.setContent {
            CourseKeeperTheme { AiSettingsScreen(model, isDemoMode = false, onBack = {}, onOpenChat = {}) }
        }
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
        scrollTo("开始连接测试")
        compose.onNodeWithText("开始连接测试").performClick()

        compose.onNodeWithText("数据接收方与费用告知").assertIsDisplayed()
        compose.onNodeWithText("费用由你选择的服务商计收；测试和重试也可能计费。", substring = true).assertIsDisplayed()
        compose.onNode(hasText("目标域名：model.example") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNode(hasText(ENDPOINT) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNodeWithText("暂不同意").performClick()
        compose.runOnIdle { assertEquals(0, probes.connections + probes.tools) }
    }

    private fun scrollTo(text: String) {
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
    }
}
