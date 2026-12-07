package com.coursekeeper.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.coursekeeper.data.CourseKeeperData
import com.coursekeeper.data.TaskDraft
import com.coursekeeper.data.model.TaskType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A01：真实 TaskWriteTools 的进程级单例（Q-3）。
 *
 * 用真实 CourseKeeperData + Room 文件库验证两点：进程内恒返回同一实例；
 * 模拟 Activity 旋转/宿主重建后再次取用，屏上预览的凭证仍可确认（无需重新预览）。
 * 单例是 object，同一测试类内只跑一个方法，避免跨方法共享数据库状态。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AiWriteToolsHolderTest {

    @Test
    fun `process-wide singleton keeps pending tokens across host rebuild`() = runTest {
        val context: Context = ApplicationProvider.getApplicationContext()

        val first = AiWriteToolsHolder.get(context)
        repeat(3) { assertSame("进程内只创建一次", first, AiWriteToolsHolder.get(context)) }

        val preview = AiWriteToolsHolder.get(context)
            .previewCreate(TaskDraft("跨重建任务", TaskType.HOMEWORK))
            .let { (it as TaskWritePreviewResult.Ready).preview }

        // 模拟旋转/宿主重建后再次取用：同一进程内仍是同一实例，凭证未失效。
        val afterRebuild = AiWriteToolsHolder.get(context)
        assertSame(first, afterRebuild)
        val receipt = (afterRebuild.confirm(preview.token) as TaskWriteResult.Success).receipt

        val repository = CourseKeeperData.get(context).repository
        assertNotNull("确认落到真实 Repository", repository.getTask(receipt.id))
        assertEquals(1, repository.snapshot().tasks.size)
    }
}
