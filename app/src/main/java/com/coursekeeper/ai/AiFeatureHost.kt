package com.coursekeeper.ai

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.coursekeeper.agent.TaskWriteTools
import com.coursekeeper.data.CourseKeeperData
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
        fun fromData(data: CourseKeeperData): AiFeatureRuntime {
            val assembly = data.aiRuntime
            return fromPorts(
                configPort = data.aiCredentials,
                credentialPort = data.aiCredentials,
                probePort = data.aiProbePort,
                sessionPort = assembly.session,
                confirmationPort = assembly.confirmationPort,
            )
        }

        fun fromDemoBundle(bundle: DemoAiBundle = DemoAiBundle()): AiFeatureRuntime = fromPorts(
            configPort = bundle.configPort,
            credentialPort = bundle.credentialPort,
            probePort = bundle.probePort,
            sessionPort = bundle.sessionPort,
            confirmationPort = bundle.confirmationPort,
        )

        /**
         * 真实接线便捷入口（A01）：[tools] 必须来自**应用级单例** `CourseKeeperData.taskWriteTools`
         * （E 持有，`by lazy`；旋转/重建不换实例），闸门按 [seedProvider] 的当前状态播种。
         *
         * 注意：本入口在内部新建闸门，**调用方拿不到同一个 [TaskWriteConfirmationPort]**；
         * 若 C/E 的 session 需要在切会话/取消时调用 `invalidateAll`，请改用 [fromPorts] 并共享外部闸门。
         *
         * 生产入口 [fromData] 使用数据层提供的共享闸门。
         */
        fun fromWriteTools(
            tools: TaskWriteTools,
            configPort: AiConfigPort,
            credentialPort: CredentialUiPort,
            probePort: AiProbePort,
            sessionPort: AgentSessionPort,
            seedProvider: AiWriteGateSeedProvider = ClosedAiWriteGateSeed,
        ): AiFeatureRuntime = fromPorts(
            configPort = configPort,
            credentialPort = credentialPort,
            probePort = probePort,
            sessionPort = sessionPort,
            confirmationPort = tools.gated(seedProvider.current()),
        )

        /**
         * 通用装配（A01 共享闸门口径，public 供真实接线）。
         *
         * 需要**运行期作废在途预览**的接线（C 的 session：切会话/取消/关闭 AI）必须自己持有闸门，
         * 让 session 与 runtime 共用同一个 [TaskWriteConfirmationPort]：
         *
         * ```
         * val gate = CourseKeeperData.taskWriteTools.gated(seed)
         * val runtime = AiFeatureRuntime.fromPorts(
         *     configPort = ..., credentialPort = ..., probePort = ..., sessionPort = session,
         *     confirmationPort = gate,
         * )
         * // session 内部在切会话/取消时调用 gate.invalidateAll(enabled, newSessionId, revision)
         * ```
         *
         * [fromWriteTools] 是"无运行期作废需求"的便捷入口（内部自建闸门，外部拿不到）；
         * demo 工厂 [fromDemoBundle] 也复用本方法，行为不变。
         */
        fun fromPorts(
            configPort: AiConfigPort,
            credentialPort: CredentialUiPort,
            probePort: AiProbePort,
            sessionPort: AgentSessionPort,
            confirmationPort: TaskWriteConfirmationPort,
        ): AiFeatureRuntime {
            val confirmationController = TaskWriteConfirmationController(confirmationPort)
            val settings = AiSettingsViewModel(configPort, credentialPort, probePort) { revision, enabled ->
                sessionPort.onConfigOrEnabledChanged(revision, enabled)
                confirmationController.onInvalidated()
            }
            return AiFeatureRuntime(
                settings,
                AgentChatViewModel(sessionPort, confirmationController),
                configPort,
                sessionPort,
                confirmationPort,
            )
        }
    }
}

/** 启动期仅持有工厂和开关快照；运行时、协程及 ViewModelStore 均延后创建。 */
class AiFeatureHost(
    val isDemoMode: Boolean,
    private val runtimeFactory: () -> AiFeatureRuntime,
    private val closeDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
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
        // 必须在 runtime = null 之前捕获：吊销时要用本次会话的三要素，而不是 false/""/0
        //（fromPorts 传入的闸门可能与 C/E 的 session 共享、跨宿主存活，重置会把它永久关死）。
        val closingRuntime = runtime
        val closingState = closingRuntime?.sessionPort?.state?.value
        scope?.cancel()
        runtime?.settingsViewModel?.clearKeyDraft()
        // 手动构造的 ViewModel 也需要释放自身作用域，避免宿主销毁后继续收集。
        viewModels?.clear()
        scope = null
        viewModels = null
        runtime = null
        mutableEnabled.value = false
        // R11：关闭 AI 时作废全部在途预览（invalidateAll 内部 revokeAll）。
        // **只吊销凭证、不改闸门三要素**：传当前 session 状态，避免共享 gate 被宿主关闭置为 disabled，
        // 否则宿主重建后预览正常、点确定却恒被拦。NonCancellable 保证不被宿主的取消带走；
        // 已提交回执在 controller 状态里，不受影响。
        if (closingRuntime != null && closingState != null) {
            CoroutineScope(closeDispatcher).launch {
                try {
                    withContext(NonCancellable) {
                        closingRuntime.confirmationPort.invalidateAll(
                            closingState.enabled,
                            closingState.sessionId,
                            closingState.configRevision,
                        )
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // 关闭路径的清理失败不能反过来崩应用：闸门随宿主关闭，凭证 5 分钟内自然过期。
                }
            }
        }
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
