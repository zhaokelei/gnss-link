package top.wxip.gpslink.mock

import android.content.Context
import android.os.Build
import android.util.Log

/**
 * Root 注入能力的动作集合（全部走 root 命令，失败只影响 root 增强本身）。
 *
 * 能做的事（比 Shizuku 权限更大，且兼容 Android 4.4）：
 *  - 自动授予本应用「模拟位置」权限：Android 6+ 写 AppOps，4.4-5.1 写系统开关，免去进开发者选项手动选择；
 *  - 关闭系统融合定位（location_mode=1 仅 GPS/传感器），停止后恢复高精度（3）；
 *  - 电池优化白名单 + active 待机分桶，降低后台被冻结概率。
 *
 * 做不到的事：Android 系统服务端会给测试 provider 写入的位置强制打 isMock=true 标记，
 * 单靠 root 命令无法抹除；要完全伪装成硬件 GPS 需要系统层 hook（LSPosed 等）。
 */
object RootOps {

    private const val TAG = "RootOps"

    /** 是否已 root 授权（读缓存，不触发 su） */
    private fun canRun(): Boolean = RootHelper.isGranted()

    /** 授予模拟位置权限的命令：Android 6+ 用 AppOps，低版本用「允许模拟位置」系统开关 */
    internal fun mockGrantCommand(pkg: String, sdk: Int = Build.VERSION.SDK_INT): String =
        if (sdk >= Build.VERSION_CODES.M) "appops set $pkg android:mock_location allow"
        else "settings put secure mock_location 1"

    /** 自动把本应用设为模拟位置应用；未 root/未授权返回 null，命令执行失败返回 false */
    fun grantMockLocation(pkg: String, timeoutMs: Long = 8_000L): Boolean? {
        if (!canRun()) return null
        val r = RootHelper.run(mockGrantCommand(pkg), timeoutMs) ?: return null
        val ok = r.first == 0
        if (!ok) Log.w(TAG, "grant mock location failed: exit=${r.first} ${r.second}")
        else Log.i(TAG, "grant mock location ok")
        return ok
    }

    /** 写入定位模式：0=关闭 1=仅GPS/传感器 2=省电/仅网络 3=高精度 */
    fun setLocationMode(mode: Int): Boolean? {
        if (!canRun()) return null
        val r = RootHelper.run("settings put secure location_mode $mode") ?: return null
        val ok = r.first == 0
        Log.i(TAG, "location_mode=$mode -> exit=${r.first}")
        return ok
    }

    /** 启动增强：自动授权模拟位置 + 电池优化白名单 + active 待机分桶 */
    fun applyStartupBoost(ctx: Context): String {
        if (!canRun()) return "Root 未授权，跳过自动增强"
        val pkg = ctx.packageName
        val sb = StringBuilder()
        val mock = grantMockLocation(pkg)
        sb.append("模拟位置授权=").append(if (mock == true) "成功" else "失败")
        val wl = RootHelper.run("dumpsys deviceidle whitelist +$pkg")
        sb.append(" · 电池白名单=").append(if (wl?.first == 0) "成功" else "失败")
        val bucket = RootHelper.run("am set-standby-bucket $pkg active")
        sb.append(" · active分桶=").append(if (bucket?.first == 0) "成功" else "失败")
        return sb.toString()
    }
}
