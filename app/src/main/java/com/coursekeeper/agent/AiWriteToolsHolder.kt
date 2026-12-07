package com.coursekeeper.agent

import android.content.Context
import com.coursekeeper.data.CourseKeeperData

/**
 * 真实 [TaskWriteTools] 的应用级持有者（A01 §7.3 / 质检 Q-3）。
 *
 * 确认凭证（pending token）只存在 [TaskWriteTools] 实例的内存里，本持有者保证**进程内只创建一次**：
 * 旋转、退出再打开页面、重建 AiFeatureHost 都拿到同一实例，屏上预览的凭证不会失效。
 * **不得**在 Composable / ViewModel / runtime factory 里 `new TaskWriteTools`——那样旋转后
 * 旧预览的 confirm 恒报 `TOKEN_MISMATCH`。
 *
 * 依赖顺序：首次 [get] 时才解析 [CourseKeeperData]（进程单例、惰性打开 Room），
 * 避免应用启动阶段就初始化数据库；不做任何网络或模型初始化。
 *
 * 进程死亡 = 凭证全失（凭证不落盘），模型侧需要重新预览——这是既定安全语义，不是缺陷。
 */
object AiWriteToolsHolder {

    @Volatile
    private var instance: TaskWriteTools? = null

    /** 进程内唯一实例；首次调用创建，之后恒返回同一对象。 */
    fun get(context: Context): TaskWriteTools = instance ?: synchronized(this) {
        instance ?: TaskWriteTools(
            RepositoryTaskWriteGateway(CourseKeeperData.get(context.applicationContext).repository),
        ).also { instance = it }
    }
}
