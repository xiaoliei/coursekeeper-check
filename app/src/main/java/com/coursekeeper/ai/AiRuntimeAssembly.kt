package com.coursekeeper.ai

/**
 * C 侧装配结果（A01 §4.5）：会话与该会话**共用同一实例**的 R08 闸门。
 *
 * A 切换真实入口时必须用 [confirmationPort] 调 `AiFeatureRuntime.fromPorts(...)`，
 * 而不是 `fromWriteTools(...)`——后者内部自建闸门，会话的 `invalidateAll` 与确认用的
 * 就不是同一把锁，切会话/关 AI 时拦不住已发出的预览。
 */
class AiRuntimeAssembly internal constructor(
    val session: AgentSessionPort,
    val confirmationPort: TaskWriteConfirmationPort,
) {
    override fun toString(): String = "AiRuntimeAssembly(session=${session.state.value.sessionId.take(8)}…)"
}
