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
 * A01：真实 TaskWriteTools 的应用级单例（Q-3；E 已把持有者并入 [CourseKeeperData]）。
 *
 * 验证三点：`CourseKeeperData.taskWriteTools` 是 `by lazy` 的进程单例；
 * 模拟旋转/宿主重建后再次取用仍是同一实例；屏上预览的凭证在重建后仍可确认（无需重新预览）。
 * 注意：CourseKeeperData 是进程级单例 + 文件库，同一测试类内只跑一个方法，避免跨方法共享数据库状态。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AiWriteToolsSingletonTest {

    @Test
    fun `application-scoped tools keep pending tokens across host rebuild`() = runTest {
        val context: Context = ApplicationProvider.getApplicationContext()
        val data = CourseKeeperData.get(context)

        val first = data.taskWriteTools
        repeat(3) { assertSame("进程内只创建一次", first, CourseKeeperData.get(context).taskWriteTools) }

        val preview = CourseKeeperData.get(context).taskWriteTools
            .previewCreate(TaskDraft("跨重建任务", TaskType.HOMEWORK))
            .let { (it as TaskWritePreviewResult.Ready).preview }

        // 模拟旋转/宿主重建后再次取用：同一进程内仍是同一实例，凭证未失效。
        val afterRebuild = CourseKeeperData.get(context).taskWriteTools
        assertSame(first, afterRebuild)
        val receipt = (afterRebuild.confirm(preview.token) as TaskWriteResult.Success).receipt

        assertNotNull("确认落到共享 Repository", data.repository.getTask(receipt.id))
        assertEquals(1, data.repository.snapshot().tasks.size)
    }
}
