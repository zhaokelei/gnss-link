package top.wxip.gpslink.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * [PredictionEngine] 的纯 JVM 单测（不依赖任何 Android 类）。
 *
 * 坐标系说明：引擎外推用「1 度 = 111320 米」的平面近似（与旧 ReceiveService.extrapolate 一致），
 * 而 [Geo.distanceMeters] 用地球半径 6371000 米的 haversine。两者的换算比是
 * R * PI / 180 / 111320 ≈ 0.9988765，所以「引擎外推 10 米」在 Geo 距离下约为 9.989 米。
 * 下面的期望值都按这个比值手算，构造新帧位置时也复用同一个位移公式，保证可复现。
 */
class PredictionEngineTest {

    private val originLat = 31.2304
    private val originLon = 121.4737

    /** 从 (lat, lon) 沿 bearingDeg 走 meters 米（与引擎相同的平面近似公式，meters 为「引擎米」） */
    private fun shift(lat: Double, lon: Double, bearingDeg: Double, meters: Double): Pair<Double, Double> {
        val rad = Math.toRadians(bearingDeg)
        val dLat = meters * cos(rad) / 111_320.0
        val dLon = meters * sin(rad) / (111_320.0 * cos(Math.toRadians(lat)))
        return Pair(lat + dLat, lon + dLon)
    }

    /** 从原点向东走 meters 米（引擎米）后的坐标 */
    private fun east(meters: Double): Pair<Double, Double> =
        shift(originLat, originLon, 90.0, meters)

    /** 某点到原点的 Geo 距离（米） */
    private fun distFromOrigin(lat: Double, lon: Double): Double =
        Geo.distanceMeters(originLat, originLon, lat, lon)

    // ------------------------------------------------------------------ 1. 静止帧

    @Test
    fun `静止帧不外推`() {
        val engine = PredictionEngine()
        val r = engine.onFrame(originLat, originLon, 0.3f, 0f, 5f, 1000L, 200L)
        assertTrue(r.accepted)
        assertFalse(r.predicting)
        assertEquals(0.0, r.jumpMeters, 0.0)
        assertEquals(0.0, r.residualMeters, 0.0)

        // elapsed = 3000，落在 1500~5000 的桥接窗口：位置不动、速度归零、标记 bridging
        val s = engine.snapshot(4000L)!!
        assertTrue(s.bridging)
        assertFalse(s.stale)
        assertEquals(0.0, s.speed.toDouble(), 0.0)
        assertTrue("静止帧不应漂移，实际距离 ${distFromOrigin(s.lat, s.lon)}", distFromOrigin(s.lat, s.lon) < 0.05)
        assertEquals(3200L, s.srcAgeMs)

        // 预测窗口内同样不动
        val inWin = engine.snapshot(2500L)!!
        assertFalse(inWin.bridging)
        assertFalse(inWin.stale)
        assertTrue(distFromOrigin(inWin.lat, inWin.lon) < 0.05)
        assertEquals(0.3, inWin.speed.toDouble(), 1e-6)
    }

    // ------------------------------------------------------------------ 2. 线性外推

    @Test
    fun `移动帧线性外推`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 100L)

        val s = engine.snapshot(2000L)!!
        assertEquals(10.0, distFromOrigin(s.lat, s.lon), 0.5)
        assertEquals(10.0, s.speed.toDouble(), 1e-4)
        assertEquals(90.0, s.bearing.toDouble(), 1e-4)
        assertFalse(s.bridging)
        assertFalse(s.stale)
        assertEquals(1100L, s.srcAgeMs)
        // 东向：纬度基本不变、经度变大
        assertEquals(originLat, s.lat, 1e-9)
        assertTrue(s.lon > originLon)
    }

    @Test
    fun `北向移动沿纬度外推`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 10f, 0f, 5f, 1000L, 0L)

        val s = engine.snapshot(2000L)!!
        assertEquals(10.0, distFromOrigin(s.lat, s.lon), 0.5)
        assertTrue("bearing=0 应向北（纬度增大）", s.lat > originLat)
        assertEquals("bearing=0 时经度不应变化", originLon, s.lon, 1e-12)
        assertEquals(0.0, s.bearing.toDouble(), 0.0)
    }

    @Test
    fun `速度阈值边界按minSpeed划分`() {
        // 0.49 < 0.5：视为静止，不外推
        val slow = PredictionEngine()
        slow.onFrame(originLat, originLon, 0.49f, 90f, 5f, 1000L, 0L)
        val sSlow = slow.snapshot(2000L)!!
        assertTrue(distFromOrigin(sSlow.lat, sSlow.lon) < 0.01)

        // 恰好 0.5：视为移动，外推 0.5m（Geo 距离约 0.499m）
        val edge = PredictionEngine()
        edge.onFrame(originLat, originLon, 0.5f, 90f, 5f, 1000L, 0L)
        val sEdge = edge.snapshot(2000L)!!
        assertEquals(0.5, distFromOrigin(sEdge.lat, sEdge.lon), 0.05)
    }

    // ------------------------------------------------------------------ 3. 外推上限

    @Test
    fun `外推上限封顶`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)

        val s1400 = engine.snapshot(2400L)!!
        assertEquals(14.0, distFromOrigin(s1400.lat, s1400.lon), 0.1)
        assertFalse(s1400.bridging)
        assertEquals(10.0, s1400.speed.toDouble(), 1e-4)

        // 恰好 1500ms：仍在预测窗口内，位置刚好到顶，输出原速度、不算桥接
        val s1500 = engine.snapshot(2500L)!!
        assertEquals(15.0, distFromOrigin(s1500.lat, s1500.lon), 0.1)
        assertFalse(s1500.bridging)
        assertFalse(s1500.stale)
        assertEquals(10.0, s1500.speed.toDouble(), 1e-4)
        assertEquals(1500L, s1500.srcAgeMs)

        // 再多 1ms 进入桥接：停在 15m 终点、速度归零
        val s1501 = engine.snapshot(2501L)!!
        assertTrue(s1501.bridging)
        assertFalse(s1501.stale)
        assertEquals(0.0, s1501.speed.toDouble(), 0.0)
        assertEquals(s1500.lat, s1501.lat, 1e-12)
        assertEquals(s1500.lon, s1501.lon, 1e-12)

        // +3000ms：仍停在 15m 终点，位置不再变化
        val s3000 = engine.snapshot(4000L)!!
        assertEquals(15.0, distFromOrigin(s3000.lat, s3000.lon), 1.0)
        assertEquals(0.0, s3000.speed.toDouble(), 0.0)
        assertTrue(s3000.bridging)
        assertFalse(s3000.stale)
        assertEquals(90.0, s3000.bearing.toDouble(), 1e-4)
        assertEquals(s1500.lat, s3000.lat, 1e-12)
        assertEquals(s1500.lon, s3000.lon, 1e-12)
        assertEquals(3000L, s3000.srcAgeMs)
    }

    // ------------------------------------------------------------------ 4. 断链 stale

    @Test
    fun `断链超过5秒标记stale`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)

        // elapsed = 5000：桥接窗口右端点，仍算 bridging
        val at5000 = engine.snapshot(6000L)!!
        assertTrue(at5000.bridging)
        assertFalse(at5000.stale)
        assertEquals(0.0, at5000.speed.toDouble(), 0.0)
        assertEquals(15.0, distFromOrigin(at5000.lat, at5000.lon), 1.0)

        // elapsed = 5001：超过 5 秒，改为 stale
        val at5001 = engine.snapshot(6001L)!!
        assertFalse(at5001.bridging)
        assertTrue(at5001.stale)
        assertEquals(0.0, at5001.speed.toDouble(), 0.0)
        assertEquals(15.0, distFromOrigin(at5001.lat, at5001.lon), 1.0)

        // elapsed = 6000：仍冻结在同一终点
        val at6000 = engine.snapshot(7000L)!!
        assertFalse(at6000.bridging)
        assertTrue(at6000.stale)
        assertEquals(at5000.lat, at6000.lat, 1e-12)
        assertEquals(at5000.lon, at6000.lon, 1e-12)
        assertEquals(6000L, at6000.srcAgeMs)
    }

    // ------------------------------------------------------------------ 5. 残差平滑

    @Test
    fun `残差平滑`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)

        // t=2500（dt=1500，恰在预测窗口内）：旧帧外推已封顶 15m，真实帧在 13m 处 → 落后 2m。
        // 第二帧速度给 0：让滑回过程只体现残差衰减，不叠加新帧自身的外推位移。
        val (lat2, lon2) = east(13.0)
        val r = engine.onFrame(lat2, lon2, 0f, 90f, 5f, 2500L, 50L)
        assertTrue(r.accepted)
        assertTrue(r.predicting)
        assertEquals(2.0, r.jumpMeters, 0.05)
        assertEquals(2.0, r.residualMeters, 0.05)
        assertEquals(2500L, engine.lastFrameAtMs)

        // +0ms：仍输出预测位置（15m），注入点不硬跳
        val (predLat, predLon) = east(15.0)
        val s0 = engine.snapshot(2500L)!!
        assertFalse(s0.bridging)
        assertFalse(s0.stale)
        assertEquals(0.0, Geo.distanceMeters(predLat, predLon, s0.lat, s0.lon), 0.05)
        assertEquals(15.0, distFromOrigin(s0.lat, s0.lon), 0.3)

        // +200ms：走到 13~15m 中间（13 + 2 * 0.5 = 14m 引擎米，Geo 约 13.984m）
        val s200 = engine.snapshot(2700L)!!
        val d200 = distFromOrigin(s200.lat, s200.lon)
        assertTrue("200ms 时应处于 13~15m 之间，实际 $d200", d200 > 13.0 && d200 < 15.0)
        assertEquals(14.0, d200, 0.1)

        // +400ms：残差归零，落回真实帧 13m
        val s400 = engine.snapshot(2900L)!!
        assertEquals(0.0, Geo.distanceMeters(lat2, lon2, s400.lat, s400.lon), 0.05)
        assertEquals(13.0, distFromOrigin(s400.lat, s400.lon), 0.2)

        // 之后保持真实帧位置（第二帧静止）
        val s500 = engine.snapshot(3000L)!!
        assertEquals(lat2, s500.lat, 1e-12)
        assertEquals(lon2, s500.lon, 1e-12)
    }

    @Test
    fun `残差叠加在新帧继续外推之上`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)

        // 第二帧仍在移动（speed=10），只是位置比预测落后 2m
        val (lat2, lon2) = east(13.0)
        val r = engine.onFrame(lat2, lon2, 10f, 90f, 5f, 2500L, 0L)
        assertTrue(r.accepted)
        assertTrue(r.predicting)
        assertEquals(2.0, r.residualMeters, 0.05)

        // 输出 = 新基准继续外推 + 衰减残差：
        // 2500: 13 + 0 + 2 = 15m；2700: 13 + 2 + 1 = 16m；2900: 13 + 4 + 0 = 17m
        assertEquals(15.0, distFromOrigin(engine.snapshot(2500L)!!.lat, engine.snapshot(2500L)!!.lon), 0.1)
        assertEquals(16.0, distFromOrigin(engine.snapshot(2700L)!!.lat, engine.snapshot(2700L)!!.lon), 0.1)
        assertEquals(17.0, distFromOrigin(engine.snapshot(2900L)!!.lat, engine.snapshot(2900L)!!.lon), 0.1)
    }

    @Test
    fun `静止帧到达后再次收到静止帧会清除残差`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)

        val (lat2, lon2) = east(13.0)
        assertTrue(engine.onFrame(lat2, lon2, 0f, 90f, 5f, 2500L, 0L).predicting)
        // 残差尚未衰减完时又来一帧静止帧：旧基准静止 → 不预测、残差清零、直接落位
        val (lat3, lon3) = east(20.0)
        val r = engine.onFrame(lat3, lon3, 0f, 90f, 5f, 2600L, 0L)
        assertTrue(r.accepted)
        assertFalse(r.predicting)
        assertEquals(0.0, r.jumpMeters, 0.0)
        assertEquals(0.0, r.residualMeters, 0.0)
        assertEquals(0.0, Geo.distanceMeters(lat3, lon3, engine.snapshot(2600L)!!.lat, engine.snapshot(2600L)!!.lon), 0.01)
        assertEquals(0L, engine.rejectedFrames)
    }

    // ------------------------------------------------------------------ 6. 跳变拒绝

    @Test
    fun `跳变拒绝`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)

        // t=1500（dt=500）：旧帧应外推到 5m，新帧在 2km 外 → 拒绝
        val (jLat, jLon) = east(2000.0)
        val r = engine.onFrame(jLat, jLon, 10f, 90f, 5f, 1500L, 0L)
        assertFalse(r.accepted)
        assertFalse(r.predicting)
        assertEquals(0.0, r.residualMeters, 0.0)
        assertTrue("jump 应接近 2km，实际 ${r.jumpMeters}", r.jumpMeters > 1900.0)
        assertEquals(1L, engine.rejectedFrames)
        assertEquals("拒帧后基准不应更新", 1000L, engine.lastFrameAtMs)

        // 注入轨迹不受影响：elapsed=500 → 仍在原点以东 5m
        val s = engine.snapshot(1500L)!!
        assertEquals(5.0, distFromOrigin(s.lat, s.lon), 0.1)
        assertTrue(distFromOrigin(s.lat, s.lon) < 10.0)
        assertEquals(10.0, s.speed.toDouble(), 1e-4)
        assertFalse(s.bridging)
        assertFalse(s.stale)

        // 连续异常帧继续被拒，计数累加，轨迹仍沿旧基准
        val r2 = engine.onFrame(jLat, jLon, 10f, 90f, 5f, 2000L, 0L)
        assertFalse(r2.accepted)
        assertEquals(2L, engine.rejectedFrames)
        assertEquals(1000L, engine.lastFrameAtMs)
        val s2 = engine.snapshot(2000L)!!
        assertEquals(10.0, distFromOrigin(s2.lat, s2.lon), 0.1)
    }

    @Test
    fun `跳变阈值150米边界`() {
        // 跳变约 148.8m（< 150）：接受，predicting=true
        val ok = PredictionEngine()
        ok.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)
        val (aLat, aLon) = east(10.0 + 149.0)   // dt=1000 时旧帧外推到 10m
        val rOk = ok.onFrame(aLat, aLon, 10f, 90f, 5f, 2000L, 0L)
        assertTrue(rOk.accepted)
        assertTrue(rOk.jumpMeters > 140.0 && rOk.jumpMeters < 150.0)
        assertTrue(rOk.predicting)
        // 跳变超过 100m：虽接受，但不记残差
        assertEquals(0.0, rOk.residualMeters, 0.0)
        assertEquals(0L, ok.rejectedFrames)

        // 跳变约 150.8m（> 150）：拒绝
        val bad = PredictionEngine()
        bad.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)
        val (bLat, bLon) = east(10.0 + 151.0)
        val rBad = bad.onFrame(bLat, bLon, 10f, 90f, 5f, 2000L, 0L)
        assertFalse(rBad.accepted)
        assertTrue(rBad.jumpMeters > 150.0)
        assertEquals(0.0, rBad.residualMeters, 0.0)
        assertEquals(1L, bad.rejectedFrames)
        assertEquals(1000L, bad.lastFrameAtMs)
    }

    @Test
    fun `跳变达到100米不记录残差`() {
        // 约 98.9m：记录残差，接受瞬间仍输出预测位置（10m 处）
        val a = PredictionEngine()
        a.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)
        val (aLat, aLon) = east(10.0 + 99.0)
        val rA = a.onFrame(aLat, aLon, 0f, 90f, 5f, 2000L, 0L)
        assertTrue(rA.accepted)
        assertTrue(rA.predicting)
        assertEquals(99.0, rA.residualMeters, 0.2)
        assertEquals(rA.jumpMeters, rA.residualMeters, 1e-9)
        val (predLat, predLon) = east(10.0)
        val sA = a.snapshot(2000L)!!
        assertEquals(0.0, Geo.distanceMeters(predLat, predLon, sA.lat, sA.lon), 0.05)

        // 约 100.9m：超过 100m 不记残差，接受后直接落在新帧位置
        val b = PredictionEngine()
        b.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)
        val (bLat, bLon) = east(10.0 + 101.0)
        val rB = b.onFrame(bLat, bLon, 0f, 90f, 5f, 2000L, 0L)
        assertTrue(rB.accepted)
        assertTrue(rB.predicting)
        assertEquals(0.0, rB.residualMeters, 0.0)
        val sB = b.snapshot(2000L)!!
        assertEquals(0.0, Geo.distanceMeters(bLat, bLon, sB.lat, sB.lon), 0.01)
    }

    // ------------------------------------------------------------------ 7. 静止瞬移

    @Test
    fun `静止时不拒绝瞬移`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 0.3f, 0f, 5f, 1000L, 0L)

        // 上一帧静止（0.3 < 0.5）：2km 外的新帧也必须立刻接受
        val (lat2, lon2) = east(2000.0)
        val r = engine.onFrame(lat2, lon2, 0.3f, 0f, 5f, 2000L, 0L)
        assertTrue(r.accepted)
        assertFalse(r.predicting)
        assertEquals("静止帧不计算跳变距离", 0.0, r.jumpMeters, 0.0)
        assertEquals(0.0, r.residualMeters, 0.0)
        assertEquals(0L, engine.rejectedFrames)
        assertEquals(2000L, engine.lastFrameAtMs)

        val s = engine.snapshot(2000L)!!
        assertTrue(Geo.distanceMeters(lat2, lon2, s.lat, s.lon) < 1.0)
        assertFalse(s.bridging)
        assertFalse(s.stale)

        // 之后即使没收到新帧，也停在新位置，不会被拉回旧位置
        val s2 = engine.snapshot(2600L)!!
        assertTrue(Geo.distanceMeters(lat2, lon2, s2.lat, s2.lon) < 1.0)
    }

    // ------------------------------------------------------------------ 8. reset

    @Test
    fun `reset清空状态`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)
        val (a, b) = east(2000.0)
        assertFalse(engine.onFrame(a, b, 10f, 90f, 5f, 1500L, 0L).accepted)
        assertEquals(1L, engine.rejectedFrames)
        assertTrue(engine.hasFrame)
        assertEquals(1000L, engine.lastFrameAtMs)
        assertNotNull(engine.snapshot(1200L))

        engine.reset()
        assertFalse(engine.hasFrame)
        assertEquals(0L, engine.lastFrameAtMs)
        assertEquals(0L, engine.rejectedFrames)
        assertNull(engine.snapshot(1500L))
        assertNull(engine.snapshot(100000L))

        // reset 后第一帧按「无旧帧」处理
        val r = engine.onFrame(originLat, originLon, 10f, 90f, 5f, 5000L, 0L)
        assertTrue(r.accepted)
        assertFalse(r.predicting)
        assertEquals(0.0, r.jumpMeters, 0.0)
        assertEquals(0.0, r.residualMeters, 0.0)
        assertEquals(5000L, engine.lastFrameAtMs)
        assertTrue(engine.hasFrame)
        assertNotNull(engine.snapshot(5000L))
        assertEquals(0L, engine.rejectedFrames)
    }

    // ------------------------------------------------------------------ 9. 桥接 / stale 后恢复

    @Test
    fun `桥接期间恢复新帧一律接受`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)
        // elapsed = 3000：桥接窗口
        assertTrue(engine.snapshot(4000L)!!.bridging)

        // 新帧在 1km 外，dt=3000 > maxPredictMs：抓不住了，必须直接跟上
        val (rLat, rLon) = east(1000.0)
        val r = engine.onFrame(rLat, rLon, 10f, 90f, 5f, 4000L, 0L)
        assertTrue(r.accepted)
        assertFalse(r.predicting)
        assertEquals(0.0, r.residualMeters, 0.0)
        assertTrue("仍应报告与封顶终点的距离，实际 ${r.jumpMeters}", r.jumpMeters > 150.0)
        assertEquals(0L, engine.rejectedFrames)
        assertEquals(4000L, engine.lastFrameAtMs)

        val s = engine.snapshot(4000L)!!
        assertFalse(s.bridging)
        assertFalse(s.stale)
        assertEquals(0.0, Geo.distanceMeters(rLat, rLon, s.lat, s.lon), 0.01)

        // 新基准继续正常外推：+1000ms → 东移 10m
        val s1 = engine.snapshot(5000L)!!
        assertEquals(10.0, Geo.distanceMeters(rLat, rLon, s1.lat, s1.lon), 0.5)
        assertFalse(s1.bridging)
        assertFalse(s1.stale)
    }

    @Test
    fun `stale之后恢复新帧`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)

        val before = engine.snapshot(8000L)!!   // elapsed = 7000 > 5000
        assertTrue(before.stale)
        assertFalse(before.bridging)

        // 100km 外、航向也完全不同的新帧：只要旧帧已超出预测窗口，就必须接受
        val (fLat, fLon) = shift(originLat, originLon, 30.0, 100_000.0)
        val r = engine.onFrame(fLat, fLon, 10f, 30f, 5f, 8000L, 0L)
        assertTrue(r.accepted)
        assertFalse(r.predicting)
        assertEquals(0.0, r.residualMeters, 0.0)
        assertEquals(0L, engine.rejectedFrames)
        assertEquals(8000L, engine.lastFrameAtMs)

        val s = engine.snapshot(8000L)!!
        assertFalse(s.stale)
        assertFalse(s.bridging)
        assertEquals(0.0, Geo.distanceMeters(fLat, fLon, s.lat, s.lon), 0.01)
        assertEquals(30.0, s.bearing.toDouble(), 1e-4)
    }

    // ------------------------------------------------------------------ 边界与参数

    @Test
    fun `从未收到帧时返回null`() {
        val engine = PredictionEngine()
        assertFalse(engine.hasFrame)
        assertEquals(0L, engine.lastFrameAtMs)
        assertEquals(0L, engine.rejectedFrames)
        assertNull(engine.snapshot(0L))
        assertNull(engine.snapshot(123456L))
    }

    @Test
    fun `时间倒退按0处理`() {
        val engine = PredictionEngine()
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)

        // timeMs 比上一帧还小：dt 视为 0 → 不外推、不记残差；跳变 = 与基准帧的实际距离
        val (nLat, nLon) = east(1.0)
        val r = engine.onFrame(nLat, nLon, 10f, 90f, 5f, 900L, 0L)
        assertTrue(r.accepted)
        assertFalse(r.predicting)
        assertEquals(0.0, r.residualMeters, 0.0)
        assertEquals(1.0, r.jumpMeters, 0.05)
        assertEquals(900L, engine.lastFrameAtMs)

        // 新基准从 1m 处继续外推：+500ms → 1 + 5 = 6m
        val s = engine.snapshot(1400L)!!
        assertEquals(6.0, distFromOrigin(s.lat, s.lon), 0.1)
        assertFalse(s.bridging)
    }

    @Test
    fun `构造参数可调`() {
        val engine = PredictionEngine(
            maxPredictMs = 200L,
            bridgeMaxMs = 1000L,
            residualDecayMs = 100L,
            minSpeed = 1f,
            jumpRejectMeters = 50.0
        )
        engine.onFrame(originLat, originLon, 2f, 90f, 5f, 0L, 0L)

        val s200 = engine.snapshot(200L)!!
        assertEquals(0.4, distFromOrigin(s200.lat, s200.lon), 0.02)   // 2 m/s * 0.2s
        assertFalse(s200.bridging)
        assertEquals(2.0, s200.speed.toDouble(), 1e-4)

        val s300 = engine.snapshot(300L)!!
        assertTrue(s300.bridging)
        assertFalse(s300.stale)
        assertEquals(0.0, s300.speed.toDouble(), 0.0)
        assertEquals(0.4, distFromOrigin(s300.lat, s300.lon), 0.02)

        val s1000 = engine.snapshot(1000L)!!
        assertTrue(s1000.bridging)

        val s1001 = engine.snapshot(1001L)!!
        assertTrue(s1001.stale)
        assertFalse(s1001.bridging)
        assertEquals(0.4, distFromOrigin(s1001.lat, s1001.lon), 0.02)

        // minSpeed=1 时 0.8 m/s 视为静止：不外推、也不做跳变拒绝
        val e2 = PredictionEngine(minSpeed = 1f, jumpRejectMeters = 50.0)
        e2.onFrame(originLat, originLon, 0.8f, 90f, 5f, 0L, 0L)
        val (fLat, fLon) = east(500.0)
        assertTrue(e2.onFrame(fLat, fLon, 0.8f, 90f, 5f, 500L, 0L).accepted)
        assertTrue(distFromOrigin(e2.snapshot(500L)!!.lat, e2.snapshot(500L)!!.lon) > 400.0)

        // jumpRejectMeters=50：约 59.9m 的跳变被拒
        val e3 = PredictionEngine(jumpRejectMeters = 50.0)
        e3.onFrame(originLat, originLon, 10f, 90f, 5f, 0L, 0L)
        val (gLat, gLon) = east(10.0 + 60.0)   // dt=1000 预测 10m，新帧在 70m → 跳变约 59.9m
        val r = e3.onFrame(gLat, gLon, 10f, 90f, 5f, 1000L, 0L)
        assertFalse(r.accepted)
        assertEquals(1L, e3.rejectedFrames)
        assertEquals(0L, e3.lastFrameAtMs)
    }

    @Test
    fun `桥接分支不叠加残差`() {
        // 把衰减时长故意调得比预测窗口还长，验证「超出预测窗口后残差不再叠加」
        val engine = PredictionEngine(residualDecayMs = 10_000L)
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 1000L, 0L)
        val (lat2, lon2) = east(13.0)
        val r = engine.onFrame(lat2, lon2, 0f, 90f, 5f, 2500L, 0L)
        assertTrue(r.predicting)
        assertEquals(2.0, r.residualMeters, 0.05)

        // 仍在预测窗口内（elapsed=1400）：叠加衰减中的残差 13 + 2 * (1 - 1400/10000) = 14.72m
        val inWin = engine.snapshot(3900L)!!
        assertFalse(inWin.bridging)
        assertEquals(14.72, distFromOrigin(inWin.lat, inWin.lon), 0.05)

        // 跨过 1500ms 进入桥接（elapsed=1501）：不再叠加残差，停在封顶终点 13m
        val outWin = engine.snapshot(4001L)!!
        assertTrue(outWin.bridging)
        assertFalse(outWin.stale)
        assertEquals(13.0, distFromOrigin(outWin.lat, outWin.lon), 0.05)
    }
    @Test
    fun `放宽断链阈值后1Hz单帧晚到不再进入断链保持`() {
        val engine = PredictionEngine().also { it.bridgeAfterMs = 3500L }
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 0L, 0L)

        // 外推封顶（1.5s）后、断链阈值（3.5s）前：位置停在封顶终点，但不亮断链保持
        val wait = engine.snapshot(2500L)!!
        assertFalse(wait.bridging)
        assertFalse(wait.stale)
        assertEquals(0f, wait.speed)
        // 1Hz 发送丢 1 帧变 2 秒间隔：仍属正常，不闪「断链保持」
        assertFalse(engine.snapshot(2000L)!!.bridging)

        // 超过 3.5 秒才进入断链保持，超过 5 秒转 stale
        assertTrue(engine.snapshot(3501L)!!.bridging)
        assertFalse(engine.snapshot(3501L)!!.stale)
        assertTrue(engine.snapshot(5001L)!!.stale)
    }

    @Test
    fun `断链阈值边界3500仍算正常3501才算断链`() {
        val engine = PredictionEngine().also { it.bridgeAfterMs = 3500L }
        engine.onFrame(originLat, originLon, 0f, 0f, 5f, 0L, 0L)
        assertFalse(engine.snapshot(3500L)!!.bridging)
        assertTrue(engine.snapshot(3501L)!!.bridging)
    }

    @Test
    fun `关闭有界预测时也不会一过帧就断链`() {
        val engine = PredictionEngine(maxPredictMs = 0L, bridgeMaxMs = 5000L).also { it.bridgeAfterMs = 3500L }
        engine.onFrame(originLat, originLon, 10f, 90f, 5f, 0L, 0L)
        // 关闭预测：位置直接停在基准帧，但 3.5 秒内不报断链保持
        assertFalse(engine.snapshot(2000L)!!.bridging)
        assertFalse(engine.snapshot(2000L)!!.stale)
        assertTrue(engine.snapshot(3501L)!!.bridging)
        assertTrue(engine.snapshot(5001L)!!.stale)
    }
}
