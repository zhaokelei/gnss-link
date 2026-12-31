package top.wxip.gpslink.xposed

import android.content.ContentResolver
import android.location.Location
import android.os.Bundle
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed / Xposed 模块入口：隐藏系统「测试位置（模拟位置）」的 isMock 标记，
 * 让地图 / 导航 App 把注入的位置当作真实 GPS 定位来用。
 *
 * 使用方式（LSPosed）：
 *  1. 在 LSPosed 管理器 → 模块 中启用「GNSS Link」；
 *  2. 作用域勾选需要伪装的导航 / 地图 App（高德、百度、腾讯、Google 地图等，可多选；
 *     LSPosed 会读取 AndroidManifest 里 xposedscope 预填推荐列表）；
 *  3. 强行停止目标 App 后重新打开即生效（注入位置由 GNSS Link 照常下发）。
 *
 * 原理：系统服务端会对 setTestProviderLocation 写入的位置强制标记 isMock=true，
 * 本模块在目标 App 进程内：
 *  - hook `Location.isMock()`（Android 12+）与 `Location.isFromMockProvider()`（旧版/兼容方法）恒返回 false；
 *  - hook `Location.getExtras()`，去掉 "mockLocation" 扩展项；
 *  - hook `Settings.Secure.getString/getInt`，把 "mock_location" 读取结果伪装成 0（旧版系统开关检测点）；
 *  - 通过 [SatMask] 连接 GNSS Link 本机卫星镜像，把发送端的真实卫星伪装为 GnssStatus 回调，
 *    让 GPS Test / 导航软件也能显示真实的卫星数量与信号（见 SatMask.kt）。
 *
 * 说明：
 *  - 只影响被 LSPosed 注入的进程（用户勾选的地图 App），不改系统文件、无需重启系统；
 *  - 不对 GNSS Link 自身生效（避免自家「系统回读 isMock」校验被误导）；
 *  - `de.robv.android.xposed.*` 只在编译期存在（libs/api-82.jar，compileOnly），
 *    运行时由 LSPosed 框架提供。
 */
class MockHideHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName ?: return
        // 自身进程：不 hook 位置/设置（保留自家 isMock 回读校验），
        // 但启动卫星镜像探针，让 GNSS Link 立刻知道「LSPosed 模块已在本进程加载生效」，
        // 这样只启用模块、还没打开地图/GPS Test 时也能显示模块正常与 Root + 模块注入
        if (pkg == SELF_PACKAGE) {
            try {
                SatMask.install(pkg, lpparam.classLoader, hooks = false)
            } catch (t: Throwable) {
                log("sat probe failed in $pkg: ${t.javaClass.simpleName}: ${t.message}")
            }
            return
        }
        try {
            hookLocation(pkg)
        } catch (t: Throwable) {
            log("hook location failed in $pkg: ${t.javaClass.simpleName}: ${t.message}")
        }
        // 系统框架进程（system_server）只做位置标记 hook，不动 Secure 设置读取 / 卫星伪装
        if (pkg != "android") {
            try {
                hookMockSetting(lpparam.classLoader)
            } catch (_: Throwable) {
            }
            // 卫星数据伪装：把接收端同步来的真实卫星伪装成系统 GnssStatus，GPS Test / 导航软件可见
            try {
                SatMask.install(pkg, lpparam.classLoader)
            } catch (t: Throwable) {
                log("sat mask install failed in $pkg: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private fun hookLocation(pkg: String) {
        val cls = Location::class.java
        // Android 12+：Location.isMock()
        hookQuietly {
            XposedHelpers.findAndHookMethod(cls, "isMock", XC_MethodReplacement.returnConstant(false))
        }
        // Android 11 及以下（新版仍保留的兼容方法）：Location.isFromMockProvider()
        hookQuietly {
            XposedHelpers.findAndHookMethod(cls, "isFromMockProvider", XC_MethodReplacement.returnConstant(false))
        }
        // 去掉 extras 里的 mockLocation 标记（部分风控/检测逻辑直接读这个 extra）
        hookQuietly {
            XposedHelpers.findAndHookMethod(cls, "getExtras", object : XC_MethodHook() {
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val b = param.getResult() as? Bundle ?: return
                    if (!b.containsKey(MOCK_EXTRA)) return
                    val copy = Bundle(b)
                    copy.remove(MOCK_EXTRA)
                    param.setResult(copy)
                }
            })
        }
        log("GNSS Link: mock flag hidden for $pkg")
    }

    private fun hookMockSetting(cl: ClassLoader) {
        val secure = XposedHelpers.findClass("android.provider.Settings\$Secure", cl)
        hookQuietly {
            XposedHelpers.findAndHookMethod(
                secure, "getString", ContentResolver::class.java, String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (param.args.size >= 2 && param.args[1] == MOCK_SETTING) param.setResult("0")
                    }
                }
            )
        }
        hookQuietly {
            XposedHelpers.findAndHookMethod(
                secure, "getInt", ContentResolver::class.java, String::class.java, Integer.TYPE,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (param.args.size >= 2 && param.args[1] == MOCK_SETTING) param.setResult(0)
                    }
                }
            )
        }
        hookQuietly {
            XposedHelpers.findAndHookMethod(
                secure, "getInt", ContentResolver::class.java, String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (param.args.size >= 2 && param.args[1] == MOCK_SETTING) param.setResult(0)
                    }
                }
            )
        }
    }

    private inline fun hookQuietly(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            // 某个方法在当前 Android 版本不存在时跳过，不影响其余 hook
        }
    }

    private fun log(msg: String) {
        try {
            XposedBridge.log(msg)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val SELF_PACKAGE = "top.wxip.gpslink"
        private const val MOCK_EXTRA = "mockLocation"
        private const val MOCK_SETTING = "mock_location"
    }
}
