package top.wxip.gpslink.core

/**
 * 自检「模拟移动」用的真实道路路线（按 OSRM 真实路网规划结果提取，坐标保留 5 位小数 ≈ 1 米精度）。
 *
 * 每条路线都有明确的起点与终点，沿真实道路行驶，包含直行、左转、右转：
 *  - shanghaiRoute：上海 人民广场 → 豫园 / 城隍庙（普通注入自检用）；
 *  - beijingRoute：北京 内务部街 → 东单北大街（单 Root 自检用）；
 *  - guangzhouRoute：广州塔 → 珠江新城（Root + 模块自检用）。
 *
 * 模拟移动按 40 km/h（11.1 m/s）从起点行驶到终点，到终点停留 [HOLD_AT_END_SEC] 秒后再从起点循环，
 * 导航软件可看到蓝点按真实道路行驶并在路口左转、右转。
 */
object SelfTestRoute {
    data class Point(val lat: Double, val lon: Double)

    data class Fix(val lat: Double, val lon: Double, val bearing: Double)

    data class TurnStats(val left: Int, val right: Int, val straight: Int, val uturn: Int)

    /** 到达终点后的停留秒数，之后从起点重新循环 */
    const val HOLD_AT_END_SEC = 5.0

    /** 一条模拟移动路线：cumulative 为各点累计里程（米），用于按里程插值 */
    class Route(
        val key: String,
        val name: String,
        /** 起点名称（界面与日志显示） */
        val startName: String,
        /** 终点名称（界面与日志显示） */
        val endName: String,
        val desc: String,
        val points: List<Point>,
        /** 行驶速度（米/秒）：11.1 ≈ 40 km/h，城市道路常见速度，导航软件按正常车速显示 */
        val speedMps: Double = 11.1
    ) {
        internal val cumulative: DoubleArray = DoubleArray(points.size).also { c ->
            var d = 0.0
            for (i in 1 until points.size) {
                d += Geo.distanceMeters(points[i - 1].lat, points[i - 1].lon, points[i].lat, points[i].lon)
                c[i] = d
            }
        }

        /** 起点到终点总长度（米） */
        val totalMeters: Double get() = cumulative.lastOrNull() ?: 0.0

        /** 跑完全程所需秒数（不含终点停留） */
        val driveSeconds: Double get() = if (speedMps > 0) totalMeters / speedMps else 0.0

        val startPoint: Point get() = points.first()
        val endPoint: Point get() = points.last()
    }

    val shanghaiRoute: Route = Route(
        key = "sh_route",
        name = "上海 · 人民广场 → 豫园 / 城隍庙",
        startName = "人民广场（广西北路口）",
        endName = "豫园 / 城隍庙（人民路口）",
        desc = "广西北路 / 广东路 / 浙江中路 / 延安东路 / 河南南路 等，含直行、左转、右转",
        points = listOf(
            Point(31.23211, 121.47520), Point(31.23226, 121.47509), Point(31.23312, 121.47448),
            Point(31.23330, 121.47492), Point(31.23366, 121.47576), Point(31.23331, 121.47612),
            Point(31.23310, 121.47633), Point(31.23299, 121.47647), Point(31.23261, 121.47677),
            Point(31.23242, 121.47692), Point(31.23234, 121.47698), Point(31.23220, 121.47709),
            Point(31.23234, 121.47736), Point(31.23250, 121.47766), Point(31.23255, 121.47777),
            Point(31.23261, 121.47794), Point(31.23268, 121.47814), Point(31.23279, 121.47849),
            Point(31.23283, 121.47863), Point(31.23286, 121.47876), Point(31.23298, 121.47929),
            Point(31.23311, 121.47976), Point(31.23316, 121.47993), Point(31.23319, 121.48003),
            Point(31.23323, 121.48025), Point(31.23325, 121.48036), Point(31.23326, 121.48054),
            Point(31.23324, 121.48073), Point(31.23320, 121.48116), Point(31.23304, 121.48194),
            Point(31.23295, 121.48218), Point(31.23283, 121.48223), Point(31.23255, 121.48230),
            Point(31.23205, 121.48240), Point(31.23119, 121.48257), Point(31.23097, 121.48262),
            Point(31.23074, 121.48267), Point(31.23052, 121.48271), Point(31.22989, 121.48285),
            Point(31.22970, 121.48288), Point(31.22930, 121.48296), Point(31.22862, 121.48310),
            Point(31.22856, 121.48311), Point(31.22827, 121.48317), Point(31.22764, 121.48337),
            Point(31.22754, 121.48342), Point(31.22686, 121.48374), Point(31.22632, 121.48403),
            Point(31.22634, 121.48417), Point(31.22640, 121.48438), Point(31.22652, 121.48467),
            Point(31.22677, 121.48534), Point(31.22703, 121.48612), Point(31.22708, 121.48628),
            Point(31.22708, 121.48631), Point(31.22712, 121.48651), Point(31.22714, 121.48664),
            Point(31.22715, 121.48674), Point(31.22720, 121.48724), Point(31.22720, 121.48733),
            Point(31.22721, 121.48739), Point(31.22725, 121.48780), Point(31.22729, 121.48814),
            Point(31.22732, 121.48834), Point(31.22735, 121.48852), Point(31.22739, 121.48867),
            Point(31.22762, 121.48945)
        )
    )

    val beijingRoute: Route = Route(
        key = "bj_route",
        name = "北京 · 内务部街 → 东单北大街",
        startName = "内务部街（东四南大街口）",
        endName = "东单北大街（西总部胡同口）",
        desc = "东四南大街 / 金宝街 / 朝阳门南小街 / 建国门内大街 / 东单北大街 等，含直行、左转、右转",
        points = listOf(
            Point(39.91768, 116.41160), Point(39.91768, 116.41154), Point(39.91768, 116.41142),
            Point(39.91752, 116.41142), Point(39.91741, 116.41143), Point(39.91727, 116.41143),
            Point(39.91697, 116.41145), Point(39.91695, 116.41145), Point(39.91657, 116.41147),
            Point(39.91635, 116.41148), Point(39.91627, 116.41148), Point(39.91566, 116.41151),
            Point(39.91558, 116.41152), Point(39.91517, 116.41154), Point(39.91511, 116.41154),
            Point(39.91488, 116.41155), Point(39.91482, 116.41155), Point(39.91433, 116.41157),
            Point(39.91416, 116.41157), Point(39.91415, 116.41171), Point(39.91415, 116.41177),
            Point(39.91415, 116.41281), Point(39.91415, 116.41321), Point(39.91414, 116.41440),
            Point(39.91414, 116.41550), Point(39.91415, 116.41674), Point(39.91415, 116.41850),
            Point(39.91415, 116.42038), Point(39.91354, 116.42042), Point(39.91286, 116.42045),
            Point(39.91209, 116.42049), Point(39.91141, 116.42052), Point(39.91072, 116.42055),
            Point(39.91023, 116.42058), Point(39.90988, 116.42061), Point(39.90889, 116.42068),
            Point(39.90880, 116.42069), Point(39.90869, 116.42069), Point(39.90839, 116.42068),
            Point(39.90739, 116.42070), Point(39.90729, 116.42070), Point(39.90722, 116.42070),
            Point(39.90710, 116.42070), Point(39.90710, 116.42032), Point(39.90708, 116.41894),
            Point(39.90707, 116.41822), Point(39.90707, 116.41716), Point(39.90704, 116.41612),
            Point(39.90703, 116.41545), Point(39.90702, 116.41462), Point(39.90695, 116.41204),
            Point(39.90695, 116.41190), Point(39.90703, 116.41190), Point(39.90708, 116.41190),
            Point(39.90727, 116.41188), Point(39.90747, 116.41187), Point(39.90758, 116.41186),
            Point(39.90766, 116.41185), Point(39.90828, 116.41181), Point(39.90830, 116.41180)
        )
    )

    val guangzhouRoute: Route = Route(
        key = "gz_route",
        name = "广州 · 广州塔 → 珠江新城",
        startName = "广州塔西（艺洲路）",
        endName = "珠江新城（花城大道·冼村路口）",
        desc = "艺洲路 / 磨碟沙路 / 猎德大桥 / 花城大道 / 猎德大道 等，含直行、左转、右转",
        points = listOf(
            Point(23.10705, 113.32385), Point(23.10701, 113.32363), Point(23.10701, 113.32329),
            Point(23.10673, 113.32330), Point(23.10645, 113.32326), Point(23.10624, 113.32317),
            Point(23.10604, 113.32303), Point(23.10586, 113.32285), Point(23.10572, 113.32265),
            Point(23.10563, 113.32244), Point(23.10557, 113.32225), Point(23.10553, 113.32191),
            Point(23.10533, 113.32192), Point(23.10504, 113.32188), Point(23.10480, 113.32178),
            Point(23.10467, 113.32175), Point(23.10465, 113.32188), Point(23.10458, 113.32223),
            Point(23.10452, 113.32244), Point(23.10445, 113.32266), Point(23.10435, 113.32292),
            Point(23.10430, 113.32324), Point(23.10427, 113.32338), Point(23.10425, 113.32362),
            Point(23.10423, 113.32384), Point(23.10422, 113.32405), Point(23.10422, 113.32433),
            Point(23.10423, 113.32453), Point(23.10423, 113.32472), Point(23.10422, 113.32480),
            Point(23.10420, 113.32563), Point(23.10419, 113.32590), Point(23.10415, 113.32826),
            Point(23.10415, 113.32837), Point(23.10414, 113.32898), Point(23.10413, 113.32945),
            Point(23.10430, 113.32942), Point(23.10483, 113.32932), Point(23.10553, 113.32919),
            Point(23.10588, 113.32914), Point(23.10599, 113.32913), Point(23.10619, 113.32909),
            Point(23.10639, 113.32907), Point(23.10655, 113.32904), Point(23.10677, 113.32902),
            Point(23.10712, 113.32900), Point(23.10741, 113.32898), Point(23.10767, 113.32896),
            Point(23.10788, 113.32894), Point(23.10804, 113.32892), Point(23.10831, 113.32887),
            Point(23.10859, 113.32884), Point(23.10869, 113.32883), Point(23.10940, 113.32875),
            Point(23.10992, 113.32866), Point(23.11128, 113.32862), Point(23.11268, 113.32855),
            Point(23.11387, 113.32850), Point(23.11606, 113.32845), Point(23.11675, 113.32845),
            Point(23.11730, 113.32844), Point(23.11764, 113.32843), Point(23.11817, 113.32845),
            Point(23.11887, 113.32846), Point(23.11926, 113.32848), Point(23.12008, 113.32847),
            Point(23.12027, 113.32846), Point(23.12039, 113.32846), Point(23.12071, 113.32844),
            Point(23.12082, 113.32843), Point(23.12110, 113.32843), Point(23.12115, 113.32804),
            Point(23.12116, 113.32787), Point(23.12119, 113.32754), Point(23.12124, 113.32686),
            Point(23.12128, 113.32648), Point(23.12134, 113.32568), Point(23.12135, 113.32559),
            Point(23.12138, 113.32530), Point(23.12138, 113.32528), Point(23.12140, 113.32505),
            Point(23.12146, 113.32425), Point(23.12149, 113.32392), Point(23.12152, 113.32352),
            Point(23.12154, 113.32315), Point(23.12156, 113.32263), Point(23.12157, 113.32245),
            Point(23.12158, 113.32203), Point(23.12165, 113.32189), Point(23.12169, 113.32157),
            Point(23.12171, 113.32124), Point(23.12175, 113.32091), Point(23.12176, 113.32083),
            Point(23.12173, 113.32075), Point(23.12169, 113.32067), Point(23.12167, 113.32065),
            Point(23.12163, 113.32064), Point(23.12158, 113.32064), Point(23.12152, 113.32067),
            Point(23.12148, 113.32072), Point(23.12144, 113.32080), Point(23.12143, 113.32092),
            Point(23.12142, 113.32101), Point(23.12139, 113.32141), Point(23.12136, 113.32180),
            Point(23.12134, 113.32199), Point(23.12131, 113.32236), Point(23.12131, 113.32240)
        )
    )

    val all: List<Route> = listOf(shanghaiRoute, beijingRoute, guangzhouRoute)

    fun find(key: String): Route? = all.firstOrNull { it.key == key }

    /**
     * 按已行驶里程在路线上采样（0 = 起点，totalMeters = 终点；超出范围自动夹到端点，不绕回）。
     * 返回插值后的经纬度与当前路段航向角（正北 0°，顺时针 0~360°）。
     */
    fun sample(route: Route, distanceMeters: Double): Fix {
        val total = route.totalMeters
        val pts = route.points
        if (total <= 0.0 || pts.size < 2) {
            val p = pts.firstOrNull() ?: Point(0.0, 0.0)
            return Fix(p.lat, p.lon, 0.0)
        }
        val d = distanceMeters.coerceIn(0.0, total)
        val cum = route.cumulative
        var lo = 0
        var hi = cum.size - 1
        while (lo < hi - 1) {
            val mid = (lo + hi) / 2
            if (cum[mid] <= d) lo = mid else hi = mid
        }
        val a = pts[lo]
        val b = pts[hi]
        val segLen = cum[hi] - cum[lo]
        val t = if (segLen > 0.0) ((d - cum[lo]) / segLen).coerceIn(0.0, 1.0) else 0.0
        val lat = a.lat + (b.lat - a.lat) * t
        val lon = a.lon + (b.lon - a.lon) * t
        return Fix(lat, lon, bearing(a.lat, a.lon, b.lat, b.lon))
    }

    /**
     * 按「模拟开始后经过的秒数」采样：起点 → 终点按车速行驶，终点停留 [HOLD_AT_END_SEC] 秒后
     * 从起点重新开始循环。导航软件看到的是从起点到终点的完整行程。
     */
    fun sampleAtTime(route: Route, elapsedSeconds: Double, holdAtEndSec: Double = HOLD_AT_END_SEC): Fix {
        val drive = route.driveSeconds
        if (drive <= 0.0) return sample(route, 0.0)
        val cycle = drive + holdAtEndSec.coerceAtLeast(0.0)
        val t = elapsedSeconds.coerceAtLeast(0.0) % cycle
        val dist = if (t >= drive) route.totalMeters else t * route.speedMps
        return sample(route, dist)
    }

    /** 起点到终点的方位角（正北 0°，顺时针 0~360°） */
    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = kotlin.math.sin(dl) * kotlin.math.cos(p2)
        val x = kotlin.math.cos(p1) * kotlin.math.sin(p2) -
            kotlin.math.sin(p1) * kotlin.math.cos(p2) * kotlin.math.cos(dl)
        return ((Math.toDegrees(kotlin.math.atan2(y, x)) % 360.0) + 360.0) % 360.0
    }

    /**
     * 统计路线转向：相邻路段航向变化 ≥15° 记为转弯，按顺时针/逆时针区分右转/左转，
     * 用来验证自检路线确实包含直行、左转与右转（大于 150° 记为掉头）。
     */
    fun turnStats(route: Route): TurnStats {
        val pts = route.points
        if (pts.size < 3) return TurnStats(0, 0, 0, 0)
        var left = 0
        var right = 0
        var straight = 0
        var uturn = 0
        var prev = bearing(pts[0].lat, pts[0].lon, pts[1].lat, pts[1].lon)
        for (i in 1 until pts.size - 1) {
            val cur = bearing(pts[i].lat, pts[i].lon, pts[i + 1].lat, pts[i + 1].lon)
            var delta = cur - prev
            while (delta > 180.0) delta -= 360.0
            while (delta < -180.0) delta += 360.0
            when {
                kotlin.math.abs(delta) < 15.0 -> straight++
                kotlin.math.abs(delta) > 150.0 -> uturn++
                delta > 0.0 -> right++
                else -> left++
            }
            prev = cur
        }
        return TurnStats(left, right, straight, uturn)
    }
}
