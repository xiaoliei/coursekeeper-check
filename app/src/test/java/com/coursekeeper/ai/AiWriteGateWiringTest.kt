package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteError
import com.coursekeeper.agent.TaskWritePreview
import com.coursekeeper.agent.TaskWritePreviewResult
import com.coursekeeper.agent.TaskWriteResult
import com.coursekeeper.data.TaskDraft
import com.coursekeeper.data.model.TaskType
import com.coursekeeper.demo.ai.DemoAiBundle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A01：R08 闸门播种（[AiWriteGateSeed] / [AiWriteGateSeedProvider]）与
 * [AiFeatureRuntime.fromWriteTools] 真实注入缝。
 *
 * 锁定：占位 provider 默认关闭（未接线写不进去）；播种后三要素匹配才允许提交；
 * invalidateAll 会同时关闸并 revoke 凭证；注入缝用外部 TaskWriteTools 构造闸门。
 * demo 路径不回归由既有 AiFeatureHostTest / TaskWriteConfirmationControllerTest 保证。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AiWriteGateWiringTest : AiViewModelTestBase() {

    private fun ready(result: TaskWritePreviewResult): TaskWritePreview =
        (result as TaskWritePreviewResult.Ready).preview

    @Test
    fun `placeholder seed keeps the gate closed until wired`() = runTest {
        val bundle = DemoAiBundle()
        val gate = bundle.taskWriteTools.gated(ClosedAiWriteGateSeed.current())
        val preview = ready(bundle.taskWriteTools.previewCreate(TaskDraft("未接线", TaskType.HOMEWORK)))

        val outcome = gate.confirm(PendingConfirmationHandle(preview, "", 0))

        assertTrue("未接线时任何确认都被拦下", outcome is TaskConfirmOutcome.AbortedBeforeCommit)
        assertEquals("不产生写入", 2, bundle.taskGateway.snapshot().tasks.size)
    }

    @Test
    fun `seeded gate commits when session and revision match`() = runTest {
        val bundle = DemoAiBundle()
        val gate = bundle.taskWriteTools.gated(AiWriteGateSeed(enabled = true, sessionId = "session-1", configRevision = 3))
        val preview = ready(bundle.taskWriteTools.previewCreate(TaskDraft("已接线", TaskType.HOMEWORK)))

        val outcome = gate.confirm(PendingConfirmationHandle(preview, "session-1", 3))

        assertTrue(outcome is TaskConfirmOutcome.Committed)
        assertEquals(3, bundle.taskGateway.snapshot().tasks.size)
    }

    @Test
    fun `stale session or revision aborts with zero writes`() = runTest {
        val bundle = DemoAiBundle()
        val gate = bundle.taskWriteTools.gated(AiWriteGateSeed(enabled = true, sessionId = "session-1", configRevision = 3))
        val preview = ready(bundle.taskWriteTools.previewCreate(TaskDraft("会话过期", TaskType.HOMEWORK)))

        assertTrue(gate.confirm(PendingConfirmationHandle(preview, "session-2", 3)) is TaskConfirmOutcome.AbortedBeforeCommit)
        assertTrue(gate.confirm(PendingConfirmationHandle(preview, "session-1", 4)) is TaskConfirmOutcome.AbortedBeforeCommit)
        assertEquals("两种不匹配都不写入", 2, bundle.taskGateway.snapshot().tasks.size)
    }

    @Test
    fun `invalidateAll closes the gate and revokes pending tokens`() = runTest {
        val bundle = DemoAiBundle()
        val gate = bundle.taskWriteTools.gated(AiWriteGateSeed(enabled = true, sessionId = "session-1", configRevision = 3))
        val preview = ready(bundle.taskWriteTools.previewCreate(TaskDraft("关闭 AI", TaskType.HOMEWORK)))

        gate.invalidateAll(false, "session-2", 4)

        assertTrue(gate.confirm(PendingConfirmationHandle(preview, "session-1", 3)) is TaskConfirmOutcome.AbortedBeforeCommit)
        // 凭证已被 revokeAll 清掉：绕过闸门直接 confirm 也必须失败。
        assertEquals(
            TaskWriteError.TOKEN_MISMATCH,
            (bundle.taskWriteTools.confirm(preview.token) as TaskWriteResult.Failure).failure.error,
        )
        assertEquals("关闭后 0 写入", 2, bundle.taskGateway.snapshot().tasks.size)
    }

    @Test
    fun `fromWriteTools wires external tools and seeds the gate from the provider`() = runTest(dispatcher) {
        val bundle = DemoAiBundle()
        val provider = AiWriteGateSeedProvider {
            AiWriteGateSeed(enabled = true, sessionId = "real-session", configRevision = 9)
        }
        val runtime = AiFeatureRuntime.fromWriteTools(
            tools = bundle.taskWriteTools,
            configPort = bundle.configPort,
            credentialPort = bundle.credentialPort,
            probePort = bundle.probePort,
            sessionPort = bundle.sessionPort,
            seedProvider = provider,
        )

        val preview = ready(bundle.taskWriteTools.previewCreate(TaskDraft("真实 runtime", TaskType.HOMEWORK)))
        val outcome = runtime.confirmationPort.confirm(
            PendingConfirmationHandle(preview, "real-session", 9),
        )

        assertTrue("闸门按 provider 播种后放行", outcome is TaskConfirmOutcome.Committed)
        assertEquals(3, bundle.taskGateway.snapshot().tasks.size)
    }

    @Test
    fun `fromWriteTools defaults to a closed gate`() = runTest(dispatcher) {
        val bundle = DemoAiBundle()
        val runtime = AiFeatureRuntime.fromWriteTools(
            tools = bundle.taskWriteTools,
            configPort = bundle.configPort,
            credentialPort = bundle.credentialPort,
            probePort = bundle.probePort,
            sessionPort = bundle.sessionPort,
        )

        val preview = ready(bundle.taskWriteTools.previewCreate(TaskDraft("默认关闭", TaskType.HOMEWORK)))
        val outcome = runtime.confirmationPort.confirm(PendingConfirmationHandle(preview, "", 0))

        assertTrue(outcome is TaskConfirmOutcome.AbortedBeforeCommit)
        assertEquals(2, bundle.taskGateway.snapshot().tasks.size)
    }

    /**
     * P1（A 复核）：`fromPorts` 必须是公共装配入口，让 session 与 runtime 共享**同一个**闸门实例——
     * `fromWriteTools` 内部自建闸门，session 侧拿不到、无法在切会话/取消时 `invalidateAll`。
     */
    @Test
    fun `fromPorts shares the external gate with the runtime`() = runTest(dispatcher) {
        val bundle = DemoAiBundle()
        val gate = bundle.taskWriteTools.gated(
            AiWriteGateSeed(enabled = true, sessionId = "session-1", configRevision = 3),
        )
        val runtime = AiFeatureRuntime.fromPorts(
            configPort = bundle.configPort,
            credentialPort = bundle.credentialPort,
            probePort = bundle.probePort,
            sessionPort = bundle.sessionPort,
            confirmationPort = gate,
        )
        assertSame("runtime 必须复用外部闸门，session 侧才能作废", gate, runtime.confirmationPort)

        val preview = ready(bundle.taskWriteTools.previewCreate(TaskDraft("共享闸门", TaskType.HOMEWORK)))
        val pending = PendingConfirmationHandle(preview, "session-1", 3)

        // session 侧切换会话：同一个 gate 作废后，runtime 的确认入口必须立刻拒绝。
        gate.invalidateAll(false, "session-2", 4)

        assertTrue(runtime.confirmationPort.confirm(pending) is TaskConfirmOutcome.AbortedBeforeCommit)
        assertEquals("切换会话后 0 写入", 2, bundle.taskGateway.snapshot().tasks.size)
    }

    /** 脱敏口径（与既有 TaskWriteConfirmationControllerTest 同源）：句柄文本不含 token。 */
    @Test
    fun `confirmation handle text never contains the raw token`() = runTest {
        val bundle = DemoAiBundle()
        val preview = ready(bundle.taskWriteTools.previewCreate(TaskDraft("脱敏", TaskType.HOMEWORK)))
        val handle = PendingConfirmationHandle(preview, "session-1", 3)

        assertFalse(handle.toString().contains(preview.token))
    }
}
