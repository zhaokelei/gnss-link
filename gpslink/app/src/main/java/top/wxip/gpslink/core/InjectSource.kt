package top.wxip.gpslink.core

/**
 * 接收端注入来源（纯逻辑，便于单测）：
 *  - 未启用 Root 或未获得 Root 授权：返回空串，日志沿用原格式；
 *  - 仅启用 Root 并已授权：Root 注入；
 *  - Root 已授权且 LSPosed 模块已接入（正在隐藏 isMock 标记）：Root + 模块注入。
 */
object InjectSource {
    const val PLAIN = "模拟位置注入"
    const val ROOT = "Root 注入"
    const val ROOT_MODULE = "Root + 模块注入"

    fun label(rootEnabled: Boolean, rootGranted: Boolean, moduleActive: Boolean): String = when {
        !rootEnabled || !rootGranted -> ""
        moduleActive -> ROOT_MODULE
        else -> ROOT
    }

    /**
     * 运行中主按钮文字：接收端在 Root 模式下显示实际注入来源；
     * 普通模式或发送端沿用「停止接收 / 停止共享」。
     */
    fun runningButtonText(
        role: String,
        rootEnabled: Boolean,
        rootGranted: Boolean,
        moduleActive: Boolean
    ): String {
        val base = if (role == "RECEIVER") "停止接收" else "停止共享"
        if (role != "RECEIVER") return base
        return when (label(rootEnabled, rootGranted, moduleActive)) {
            ROOT_MODULE -> "正在用 Root + 模块注入"
            ROOT -> "正在用单 Root 注入"
            else -> base
        }
    }
}
