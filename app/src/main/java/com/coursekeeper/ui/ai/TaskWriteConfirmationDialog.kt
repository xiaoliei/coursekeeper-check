package com.coursekeeper.ui.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.coursekeeper.agent.TaskWriteTool
import com.coursekeeper.ai.*
import com.coursekeeper.ui.theme.*

/** 只读取句柄的安全视图；原始确认凭证不进入组件或展示文本。 */
@Composable
fun TaskWriteConfirmationDialog(
    state: TaskWriteConfirmationUiState,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onDismissResult: () -> Unit,
) {
    if (state is TaskWriteConfirmationUiState.Idle) return
    val handle = when (state) {
        is TaskWriteConfirmationUiState.AwaitingUser -> state.handle
        is TaskWriteConfirmationUiState.Submitting -> state.handle
        else -> null
    }
    val submitting = state is TaskWriteConfirmationUiState.Submitting
    val title = if (handle != null) when (handle.modelView.tool) {
        TaskWriteTool.CREATE -> "确认新建任务"
        TaskWriteTool.UPDATE -> "确认修改任务"
        TaskWriteTool.COMPLETE -> "确认任务状态变更"
    } else when (state) {
        is TaskWriteConfirmationUiState.Succeeded -> "任务处理结果"
        is TaskWriteConfirmationUiState.Failed -> "写入未完成"
        else -> "本次确认已取消"
    }
    AlertDialog(
        onDismissRequest = { if (!submitting) { if (handle != null) onCancel() else onDismissResult() } },
        properties = DialogProperties(dismissOnBackPress = !submitting, dismissOnClickOutside = !submitting),
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (handle != null) {
                    val preview = handle.modelView
                    preview.target?.let { target ->
                        Text(target.title, color = KeeperInk, fontWeight = FontWeight.SemiBold)
                        Text("版本 v${target.version}", color = KeeperMuted, fontSize = 12.sp)
                    }
                    if (preview.changes.isEmpty()) Text(
                        if (preview.tool == TaskWriteTool.UPDATE) "没有字段变化，确认后仍会生成新版本。"
                        else "没有字段变化；任务已是目标状态时不会重复写入。", color = AiWarning)
                    preview.changes.forEach { change ->
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(when (change.field) {
                                "title" -> "任务标题"
                                "type" -> "任务类型"
                                "dueAt" -> "截止时间"
                                "courseId" -> "关联课程"
                                "status" -> "任务状态"
                                else -> change.field
                            }, fontWeight = FontWeight.SemiBold, color = KeeperInk)
                            Text("原值：${change.before ?: "未设置"}", color = KeeperMuted, fontSize = 12.sp)
                            if (change.after == null) Text("将清空", color = AiWarning, fontWeight = FontWeight.Bold,
                                modifier = Modifier.background(Color(0xFFFFE9DC), RoundedCornerShape(6.dp)).padding(horizontal = 10.dp, vertical = 6.dp))
                            else Text("新值：${change.after}", color = KeeperBlue, fontSize = 13.sp)
                        }
                    }
                    if (preview.risks.isNotEmpty()) Column(
                        Modifier.fillMaxWidth().background(Color(0xFFFFF0DD), RoundedCornerShape(10.dp)).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("请留意", color = AiWarning, fontWeight = FontWeight.SemiBold)
                        preview.risks.forEach { Text("• $it", color = AiWarning, fontSize = 12.sp) }
                    }
                    if (submitting) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else when (state) {
                    is TaskWriteConfirmationUiState.Succeeded -> {
                        Text(state.summary, color = KeeperInk)
                        Text("任务版本 v${state.receipt.version}", color = KeeperMuted)
                        if (state.receipt.replayed) Text("此请求此前已处理，本次返回已有回执，没有重复写入。", color = KeeperBlue)
                        if (!state.receipt.changed) Text("任务已是目标状态，本次没有变更。", color = KeeperMuted)
                    }
                    is TaskWriteConfirmationUiState.Failed -> {
                        Text(state.message, color = MaterialTheme.colorScheme.error)
                        state.error?.let { error ->
                            val guidance = taskWriteErrorGuidance(error)
                            if (!state.message.contains(guidance)) Text(guidance, color = KeeperMuted)
                        }
                    }
                    is TaskWriteConfirmationUiState.Aborted -> {
                        Text(state.message, color = KeeperInk)
                        Text("本次确认未写入任务。", color = KeeperMuted)
                    }
                    else -> Unit
                }
            }
        },
        confirmButton = {
            if (handle != null) Button(onClick = onConfirm, enabled = !submitting) { Text(if (submitting) "正在提交…" else "确认写入") }
            else TextButton(onClick = onDismissResult) { Text("知道了") }
        },
        dismissButton = {
            if (handle != null) TextButton(onClick = onCancel, enabled = !submitting) { Text("取消") }
        },
    )
}
