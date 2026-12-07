package com.coursekeeper.ai

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.coursekeeper.demo.ai.DemoAiBundle
import com.coursekeeper.ui.ai.AgentChatScreen
import com.coursekeeper.ui.ai.AiSettingsScreen
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class AiRoute { Settings, Chat }

class AiFeatureRuntime(
    val settingsViewModel: AiSettingsViewModel,
    val chatViewModel: AgentChatViewModel,
    val configPort: AiConfigPort,
    val sessionPort: AgentSessionPort,
    val confirmationPort: TaskWriteConfirmationPort,
) {
    companion object {
        fun fromDemoBundle(bundle: DemoAiBundle = DemoAiBundle()): AiFeatureRuntime {
            val confirmationController = TaskWriteConfirmationController(bundle.confirmationPort)
            val settings = AiSettingsViewModel(bundle.configPort, bundle.credentialPort, bundle.probePort) { revision, enabled ->
                bundle.sessionPort.onConfigOrEnabledChanged(revision, enabled)
                confirmationController.onInvalidated()
            }
            return AiFeatureRuntime(settings, AgentChatViewModel(bundle.sessionPort, confirmationController),
                bundle.configPort, bundle.sessionPort, bundle.confirmationPort)
        }
    }
}

/** 启动期仅持有工厂和开关快照；运行时、协程及 ViewModelStore 均延后创建。 */
class AiFeatureHost(val isDemoMode: Boolean, private val runtimeFactory: () -> AiFeatureRuntime) {
    private val mutableEnabled = MutableStateFlow(false)
    val aiEnabled: StateFlow<Boolean> = mutableEnabled.asStateFlow()
    private var runtime: AiFeatureRuntime? = null
    private var scope: CoroutineScope? = null
    private var viewModels: ViewModelStore? = null
    private var closed = false

    @Synchronized
    fun ensureRuntime(): AiFeatureRuntime {
        check(!closed) { "AI 宿主已关闭" }
        runtime?.let { return it }
        val created = runtimeFactory()
        val store = ViewModelStore()
        val provider = ViewModelProvider(
            store,
            viewModelFactory {
                initializer { created.settingsViewModel }
                initializer { created.chatViewModel }
            },
        )
        provider["ai-settings", AiSettingsViewModel::class.java]
        provider["ai-chat", AgentChatViewModel::class.java]
        viewModels = store
        runtime = created
        mutableEnabled.value = created.configPort.config.value.enabled
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { owner ->
            owner.launch(start = CoroutineStart.UNDISPATCHED) {
                created.configPort.config.collect { mutableEnabled.value = it.enabled }
            }
        }
        return created
    }

    @Synchronized
    fun quickDisableAi() {
        if (!closed) runtime?.settingsViewModel?.setEnabled(false)
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        scope?.cancel()
        runtime?.settingsViewModel?.clearKeyDraft()
        // 手动构造的 ViewModel 也需要释放自身作用域，避免宿主销毁后继续收集。
        viewModels?.clear()
        scope = null
        viewModels = null
        runtime = null
        mutableEnabled.value = false
    }
}

@Composable
fun AiFeatureOverlay(
    host: AiFeatureHost,
    route: AiRoute,
    onRouteChange: (AiRoute) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val runtime = remember(host) { host.ensureRuntime() }
    when (route) {
        AiRoute.Settings -> AiSettingsScreen(runtime.settingsViewModel, host.isDemoMode,
            onBack = onClose, onOpenChat = { onRouteChange(AiRoute.Chat) }, modifier = modifier)
        AiRoute.Chat -> AgentChatScreen(runtime.chatViewModel, host.isDemoMode,
            onBack = onClose, onOpenSettings = { onRouteChange(AiRoute.Settings) },
            onQuickDisableAi = host::quickDisableAi, modifier = modifier)
    }
}
