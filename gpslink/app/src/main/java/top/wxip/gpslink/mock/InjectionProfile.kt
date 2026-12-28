package top.wxip.gpslink.mock

import android.content.Context
import android.location.LocationManager
import android.os.Build
import top.wxip.gpslink.core.Prefs

/**
 * 注入档案：决定往哪些系统定位提供者（provider）写模拟位置。
 *
 * 为什么需要多套档案：不同 ROM / 地图 App 读取的 provider 不一样。
 *  - 高德、百度、腾讯地图多数读 gps；
 *  - Google 系与部分车机读 fused（Android 12+ 才暴露给应用）；
 *  - 没有 GPS 模块的平板/车机只有 network / fused；
 *  - 个别 ROM 顶替 fused 反而会被系统融合引擎覆盖，需要只写 gps。
 * 之前只固定写 gps/network/fused 三个，个别机型上会出现"显示注入中但地图不动"或反被真实位置覆盖。
 */
enum class InjectionProfile(
    val key: String,
    val label: String,
    val desc: String
) {
    /** 按机型与系统能力自动选一组最稳的 provider，失败时逐级回退 */
    AUTO(
        "auto",
        "智能适配",
        "按机型与系统能力自动选择提供者组合，个别源写入失败自动跳过，适合绝大多数设备。"
    ),

    /** 只顶替 gps：最贴近真实 GPS，兼容高德/百度/腾讯等直接读 gps 的导航 */
    GPS_ONLY(
        "gps_only",
        "纯 GPS 透传",
        "只顶替 gps 提供者，最贴近真机 GPS 行为；适合有 GPS 的手机与主流导航软件。"
    ),

    /** gps + network：不带 fused，兼容读网络定位的老应用与部分车机 */
    STANDARD_GNSS(
        "standard",
        "标准 GNSS",
        "同时顶替 gps 与 network，覆盖大多数导航与定位 SDK，不触碰 fused。"
    ),

    /** network + fused：给没有 GPS 模块的平板/车机 */
    NO_GNSS_COMPAT(
        "no_gnss",
        "无 GPS 平板兼容",
        "为没有 GPS 模块的平板/车机准备：只顶替 network 与 fused，不依赖 GPS 硬件。"
    ),

    /** fused 放最前：给只认融合定位的地图应用 */
    FUSED_PRIORITY(
        "fused",
        "融合直通优先",
        "优先写入 fused（Android 12+），适合只读取融合定位的地图应用；低版本自动退回 gps+network。"
    );

    companion object {
        fun of(key: String?): InjectionProfile =
            values().firstOrNull { it.key == key } ?: AUTO
    }
}

/** 注入档案与 provider 列表的映射、持久化 */
object InjectionProfiles {

    const val PROVIDER_GPS = LocationManager.GPS_PROVIDER
    const val PROVIDER_NETWORK = LocationManager.NETWORK_PROVIDER

    /** fused 从 Android 12（API 31）起才作为独立 provider 暴露给应用 */
    const val PROVIDER_FUSED = "fused"

    /** 按档案与系统能力给出要顶替的 provider，顺序即写入顺序 */
    fun providersFor(
        profile: InjectionProfile,
        sdk: Int = Build.VERSION.SDK_INT,
        hasGpsHardware: Boolean = true
    ): List<String> {
        val fused = sdk >= Build.VERSION_CODES.S
        return when (profile) {
            InjectionProfile.AUTO -> buildList {
                if (hasGpsHardware) add(PROVIDER_GPS)
                add(PROVIDER_NETWORK)
                if (fused) add(PROVIDER_FUSED)
                // 连 network 都没有的极端设备兜底：至少保证列表非空
                if (isEmpty()) add(PROVIDER_GPS)
            }
            InjectionProfile.GPS_ONLY -> listOf(PROVIDER_GPS)
            InjectionProfile.STANDARD_GNSS -> listOf(PROVIDER_GPS, PROVIDER_NETWORK)
            InjectionProfile.NO_GNSS_COMPAT -> buildList {
                add(PROVIDER_NETWORK)
                if (fused) add(PROVIDER_FUSED)
            }
            InjectionProfile.FUSED_PRIORITY -> buildList {
                if (fused) add(PROVIDER_FUSED)
                if (hasGpsHardware) add(PROVIDER_GPS)
                add(PROVIDER_NETWORK)
            }
        }
    }

    /**
     * 系统里可能被我们注册过的全部 provider（用于 release 清理）。
     * 不区分档案：进程被杀后下次启动不知道上次用的是哪套，全部清一遍最安全。
     */
    fun allProviders(sdk: Int = Build.VERSION.SDK_INT): List<String> = buildList {
        add(PROVIDER_GPS)
        add(PROVIDER_NETWORK)
        if (sdk >= Build.VERSION_CODES.S) add(PROVIDER_FUSED)
    }

    fun load(ctx: Context): InjectionProfile = InjectionProfile.of(Prefs.loadInjectProfile(ctx))

    fun save(ctx: Context, profile: InjectionProfile) =
        Prefs.saveInjectProfile(ctx, profile.key)
}
