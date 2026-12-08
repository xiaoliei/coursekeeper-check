package com.coursekeeper.ai

import com.coursekeeper.agent.TaskWriteTools

/**
 * R08 确认闸门的初始状态（A01 §7.3，D 已勾选转正）。
 *
 * 三个字段分别由谁提供（接线时必须按此传，缺一个都不能放开写入）：
 * - [enabled]：**存储**归 E 的 [AiConfigPort]；**A** 的配置页负责启用开关与连接/工具能力验证，
 *   只有当前 revision 通过验证且用户启用后才为 true；
 * - [sessionId]：**C** 的 AgentRuntime——每次新会话、取消当前运行都必须变化；
 * - [configRevision]：**E** 的配置存储——与 `AiConfigSnapshot.revision` 同源，保存配置即递增。
 *
 * 三者任一与预览时不一致，confirm 返回 [TaskConfirmOutcome.AbortedBeforeCommit]（不写库）。
 */
data class AiWriteGateSeed(
    val enabled: Boolean = false,
    val sessionId: String = "",
    val configRevision: Long = 0L,
)

/** 闸门初始状态来源。A/C/E 接线后由真实实现提供；未接线前用 [ClosedAiWriteGateSeed]。 */
fun interface AiWriteGateSeedProvider {
    fun current(): AiWriteGateSeed
}

/**
 * 占位实现（默认关闭）：AI 关闭、无会话、revision 0。
 * 任何 confirm 都会 `AbortedBeforeCommit`，直到真实 provider 完成播种——
 * 宁可"未接线时写不进去"，也不让未校验的配置带着写入能力上线。
 */
object ClosedAiWriteGateSeed : AiWriteGateSeedProvider {
    override fun current(): AiWriteGateSeed = AiWriteGateSeed()
}

/** 用给定初始状态构造 R08 闸门（真实写入路径的统一入口）。 */
fun TaskWriteTools.gated(
    seed: AiWriteGateSeed = ClosedAiWriteGateSeed.current(),
): GatedTaskWriteConfirmationPort =
    GatedTaskWriteConfirmationPort(this, seed.enabled, seed.sessionId, seed.configRevision)
