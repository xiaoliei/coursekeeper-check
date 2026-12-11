package com.coursekeeper.data

import android.content.Context
import com.coursekeeper.agent.RepositoryTaskWriteGateway
import com.coursekeeper.agent.TaskWriteTools
import com.coursekeeper.agent.query.AgentQueryTools
import com.coursekeeper.agent.query.SnapshotSource
import com.coursekeeper.ai.AgentCompletion
import com.coursekeeper.ai.AgentRuntime
import com.coursekeeper.ai.AiProbePort
import com.coursekeeper.ai.AiRuntimeAssembly
import com.coursekeeper.ai.ClosedAiWriteGateSeed
import com.coursekeeper.ai.gated
import com.coursekeeper.data.ai.AiCredentialStore
import com.coursekeeper.data.ai.ModelAdapter
import com.coursekeeper.data.ai.RealAiProbePort
import com.coursekeeper.data.local.CourseKeeperDatabase
import com.coursekeeper.data.settings.SettingsStore
import com.coursekeeper.data.sync.SchoolAdapter
import com.coursekeeper.data.sync.SyncCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Shared integration entry for A/B/C/D/F; constructed without network requests or model setup. */
class CourseKeeperData private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val database = CourseKeeperDatabase.open(context)
    val repository = CourseKeeperRepository(database)
    val settings = SettingsStore(context)
    /** 首屏只创建基础数据层；用户进入 AI 功能后才初始化凭据与写工具。 */
    val aiCredentials: AiCredentialStore by lazy { AiCredentialStore.create(appContext) }
    /** F 的真实探测端口（A01 §4.2）：与凭据存储共享应用级单例，探测通过标记原子回写。 */
    val aiProbePort: AiProbePort by lazy {
        RealAiProbePort(aiCredentials, ModelAdapter(aiCredentials.authProvider))
    }
    val taskWriteTools: TaskWriteTools by lazy { TaskWriteTools(RepositoryTaskWriteGateway(repository)) }

    /** C 的装配作用域：只承载凭据变更回调，不参与首屏初始化（真·惰性，R01/R07）。 */
    private val aiScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 真实对话会话（A01 §4.3/§4.5）：与写工具单例共用同一把 R08 闸门，
     * 创建后异步绑定 E 的 `bindRuntimeInvalidator`（不绑定则 `setEnabled(true)` 会被拒）。
     */
    val aiRuntime: AiRuntimeAssembly by lazy {
        val adapter = ModelAdapter(aiCredentials.authProvider)
        val gate = taskWriteTools.gated(ClosedAiWriteGateSeed.current())
        val runtime = AgentRuntime(
            client = AgentCompletion { request ->
                adapter.chatCompletion(
                    normalizedEndpoint = request.endpoint,
                    configRevision = request.configRevision,
                    model = request.model,
                    messages = request.messages,
                    tools = request.tools,
                    maxTokens = request.maxTokens,
                )
            },
            config = aiCredentials.config,
            query = AgentQueryTools(SnapshotSource { repository.snapshot() }),
            writeTools = taskWriteTools,
            gate = gate,
        )
        aiScope.launch { runtime.bindInvalidator(aiCredentials) }
        AiRuntimeAssembly(runtime, gate)
    }
    private var sync: SyncCoordinator? = null
    private var boundAdapter: SchoolAdapter? = null

    @Synchronized
    fun syncCoordinator(adapter: SchoolAdapter): SyncCoordinator {
        require(boundAdapter == null || boundAdapter === adapter) { "Reuse the application-scoped SchoolAdapter" }
        return sync ?: SyncCoordinator(repository, adapter).also { sync = it; boundAdapter = adapter }
    }

    companion object {
        @Volatile private var instance: CourseKeeperData? = null

        fun get(context: Context): CourseKeeperData = instance ?: synchronized(this) {
            instance ?: CourseKeeperData(context.applicationContext).also { instance = it }
        }
    }
}
