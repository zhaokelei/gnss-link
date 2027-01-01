package top.wxip.gpslink.xposed

import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.lang.reflect.Method
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * LSPosed 模块内的「卫星数据伪装」（GPS Test / 导航软件也能看到真实卫星）。
 *
 * 数据来源：GNSS Link 接收端在本机 127.0.0.1:47811 开的卫星镜像（SatMirrorServer），
 * 把发送端通过 T_SAT 同步过来的真实卫星列表实时转发出来；本模块在目标 App 进程内连接该端口：
 *  1. 连上后先发一行 `{"t":"HELLO","pkg":"<目标包名>"}`，GNSS Link 据此判定「Root + 模块注入」；
 *  2. 每收到一行 T_SAT JSON，就更新卫星列表（svid / 星座 / 载噪比 / 仰角 / 方位角 / 是否参与定位 / 频率）；
 *  3. hook 目标进程里 LocationManager.registerGnssStatusCallback 的各个重载，记住回调；
 *  4. hook GnssStatus 的全部 getter：数据非空时忽略原对象、返回发送端的真实卫星数据；
 *     并用一个 Unsafe 分配的空壳 GnssStatus 实例驱动 `onSatelliteStatusChanged` 回调，
 *     这样即使设备没有 GPS 硬件、系统从不回调，GPS Test 一类依赖 GnssStatus 的软件也能显示卫星。
 *
 * 未收到卫星数据（GNSS Link 未在接收 / 未连发送端 / 镜像断开）时，所有 getter 走原逻辑，不做任何干预。
 * 全部用类名字符串反射访问（GnssStatus 是 API 24+，模块代码要兼容更老的被注入 App）。
 */
object SatMask {

    private const val TAG = "GnssLinkSatMask"
    private const val PORT = 47811
    private const val RECONNECT_DELAY_MS = 1500L

    /** 镜像断开后保留最后一次卫星数据的时长（毫秒），避免短暂重连期间闪回真实 GPS 卫星 */
    private const val STALE_MS = 12_000L

    private class Sat(
        val svid: Int,
        val constellation: Int,
        val cn0: Float,
        val freqHz: Float,
        val used: Boolean,
        val elevation: Float,
        val azimuth: Float
    )

    private class RegisteredCallback(val callback: Any, val executor: Any?, val handler: Any?)

    @Volatile
    private var sats: List<Sat> = emptyList()

    private val callbacks = CopyOnWriteArrayList<RegisteredCallback>()

    /** 只清一次：镜头/进程切换时记录已经挂过拦截 hook 的回调类，避免重复 hook */
    private val hookedCbClasses = HashSet<String>()

    /** 标记「这次 onSatelliteStatusChanged 是模块主动派发的假数据」，此时不拦截 */
    private val dispatching = ThreadLocal<Boolean>()

    /** 最近一次收到卫星快照的时刻（ms） */
    @Volatile
    private var lastSatDataAt = 0L

    /** 延迟创建主线程 Handler：避免个别进程在 handleLoadPackage 早期 Looper 尚未就绪导致类初始化失败 */
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /** 空壳 GnssStatus 实例（Unsafe.allocateInstance，不跑构造器；所有 getter 已被我们 hook） */
    @Volatile
    private var fakeStatus: Any? = null

    @Volatile
    private var started = false

    /**
     * @param hooks true=完整安装（hook GnssStatus / LocationManager，用于地图、GPS Test 等目标应用）；
     *              false=只启动卫星镜像探针（用于 GNSS Link 自身进程：不 hook 自身位置回调，
     *                    仅向卫星镜像发 HELLO，让接收端立刻知道 LSPosed 模块已加载生效）
     */
    fun install(pkg: String, cl: ClassLoader, hooks: Boolean = true) {
        if (started) return
        started = true
        if (hooks) {
            try {
                hookGnssStatus(cl)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: hookGnssStatus failed in $pkg: ${t.message}")
            }
            try {
                hookLocationManager(cl)
            } catch (t: Throwable) {
                XposedBridge.log("$TAG: hookLocationManager failed in $pkg: ${t.message}")
            }
        }
        // 卫星数据源与「模块在线」上报：即使两个 hook 都失败也要启动，保证 GNSS Link 能判定模块已接入
        try {
            startFeed(pkg)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: startFeed failed in $pkg: ${t.message}")
        }
    }

    // ---------------------------------------------------------------- GnssStatus getter hooks

    private fun hookGnssStatus(cl: ClassLoader) {
        val cls = try {
            XposedHelpers.findClass("android.location.GnssStatus", cl)
        } catch (_: Throwable) {
            return // API < 24 没有 GnssStatus，直接跳过
        }
        fakeStatus = try {
            allocateWithoutCtor(cls)
        } catch (t: Throwable) {
            // Unsafe 被 ROM 拦截时再用构造器兜底（各版本构造参数不同，用默认值填充）
            try {
                allocateWithCtor(cls)
            } catch (t2: Throwable) {
                XposedBridge.log("$TAG: allocate GnssStatus failed: ${t.message} / ${t2.message}")
                null
            }
        }
        val boolGetters = setOf("usedInFix", "hasAlmanacData", "hasEphemerisData", "hasCarrierFrequencyHz")
        val floatGetters = setOf(
            "getCn0DbHz", "getBasebandCn0DbHz", "getElevationDegrees", "getAzimuthDegrees", "getCarrierFrequencyHz"
        )
        val intGetters = setOf("getSvid", "getConstellationType")
        for (m in allDeclaredMethods(cls)) {
            val n = m.name
            try {
                when {
                    n == "getSatelliteCount" && m.parameterTypes.isEmpty() -> hookCount(m)
                    n in boolGetters && m.parameterTypes.size == 1 -> hookBool(m, n)
                    n in floatGetters && m.parameterTypes.size == 1 -> hookFloat(m, n)
                    n in intGetters && m.parameterTypes.size == 1 -> hookInt(m, n)
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** 任意一次 getter 调用时，若还没有可派发的空壳实例，就把真实 GnssStatus 实例（thisObject）留作兜底 */
    private fun rememberStatus(param: XC_MethodHook.MethodHookParam) {
        if (fakeStatus == null) {
            val self = param.thisObject
            if (self != null) fakeStatus = self
        }
    }

    private fun hookCount(m: Method) {
        XposedBridge.hookMethod(m, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                rememberStatus(param)
                val list = sats
                if (list.isNotEmpty()) param.setResult(list.size)
            }
        })
    }

    private fun hookBool(m: Method, name: String) {
        XposedBridge.hookMethod(m, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val list = sats
                val idx = indexOf(param, list.size) ?: return
                val sat = list[idx]
                val v = when (name) {
                    "usedInFix" -> sat.used
                    "hasAlmanacData", "hasEphemerisData" -> true
                    "hasCarrierFrequencyHz" -> sat.freqHz > 0f
                    else -> return
                }
                param.setResult(v)
            }
        })
    }

    private fun hookFloat(m: Method, name: String) {
        XposedBridge.hookMethod(m, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val list = sats
                val idx = indexOf(param, list.size) ?: return
                val sat = list[idx]
                val v = when (name) {
                    "getCn0DbHz", "getBasebandCn0DbHz" -> sat.cn0
                    "getElevationDegrees" -> sat.elevation
                    "getAzimuthDegrees" -> sat.azimuth
                    "getCarrierFrequencyHz" -> sat.freqHz
                    else -> return
                }
                param.setResult(v)
            }
        })
    }

    private fun hookInt(m: Method, name: String) {
        XposedBridge.hookMethod(m, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                val list = sats
                val idx = indexOf(param, list.size) ?: return
                val sat = list[idx]
                val v = when (name) {
                    "getSvid" -> sat.svid
                    "getConstellationType" -> sat.constellation
                    else -> return
                }
                param.setResult(v)
            }
        })
    }

    private fun indexOf(param: XC_MethodHook.MethodHookParam, size: Int): Int? {
        rememberStatus(param)
        val idx = (param.args.firstOrNull() as? Number)?.toInt() ?: return null
        return if (idx in 0 until size) idx else null
    }

    // ---------------------------------------------------------------- LocationManager callback hooks

    private fun hookLocationManager(cl: ClassLoader) {
        val cls = try {
            XposedHelpers.findClass("android.location.LocationManager", cl)
        } catch (_: Throwable) {
            return
        }
        for (m in allDeclaredMethods(cls)) {
            try {
                when (m.name) {
                    "registerGnssStatusCallback" -> XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            var cb: Any? = null
                            var executor: Any? = null
                            var handler: Any? = null
                            for (a in param.args) {
                                if (a == null) continue
                                when {
                                    isGnssCallback(a) -> cb = a
                                    a is java.util.concurrent.Executor -> executor = a
                                    a is Handler -> handler = a
                                }
                            }
                            val c = cb ?: return
                            addCallback(RegisteredCallback(c, executor, handler))
                        }
                    })
                    "unregisterGnssStatusCallback" -> XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val c = param.args.firstOrNull() ?: return
                            callbacks.removeAll { it.callback === c }
                        }
                    })
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun isGnssCallback(a: Any): Boolean {
        var c: Class<*>? = a.javaClass
        while (c != null) {
            if (c.name.endsWith("GnssStatus\$Callback")) return true
            c = c.superclass
        }
        return false
    }

    private fun addCallback(c: RegisteredCallback) {
        callbacks.removeAll { it.callback === c.callback }
        callbacks.add(c)
        // 拦截系统真实卫星回调：有模拟卫星数据期间，系统发来的 onSatelliteStatusChanged 一律吞掉，
        // 避免 GPS Test 等在一秒真卫星、一秒注入卫星之间来回切换
        hookCallbackClass(c.callback)
        // 注册时已有卫星数据就立即回调一次，GPS Test 打开就能看到
        dispatchTo(c)
    }

    /** hook 目标 App 回调实现类的 onSatelliteStatusChanged：模块有模拟卫星数据时屏蔽系统真实回调 */
    private fun hookCallbackClass(callback: Any) {
        try {
            val cls = callback.javaClass
            synchronized(hookedCbClasses) {
                if (!hookedCbClasses.add(cls.name)) return
            }
            var m: Method? = null
            var cur: Class<*>? = cls
            while (cur != null && m == null) {
                m = cur.declaredMethods.firstOrNull {
                    it.name == "onSatelliteStatusChanged" && it.parameterTypes.size == 1
                }
                cur = cur.superclass
            }
            val target = m ?: return
            XposedBridge.hookMethod(target, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    if (dispatching.get() == true) return
                    // 只有在「有模拟卫星数据 + 能派发假回调（fakeStatus 可用）」时才吞掉真实回调，
                    // 否则放行，避免极端 ROM 下两边都没有回调导致 GPS Test 一片空白
                    if (sats.isNotEmpty() && fakeStatus != null) param.setResult(null)
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: hookCallbackClass failed: ${t.message}")
        }
    }

    // ---------------------------------------------------------------- 卫星数据分发

    private fun dispatchAll() {
        if (sats.isEmpty()) return
        for (c in callbacks) dispatchTo(c)
    }

    private fun dispatchTo(c: RegisteredCallback) {
        val st = fakeStatus ?: return
        if (sats.isEmpty()) return
        val r = Runnable {
            val prev = dispatching.get()
            dispatching.set(true)
            try {
                XposedHelpers.callMethod(c.callback, "onSatelliteStatusChanged", st)
            } catch (_: Throwable) {
            } finally {
                dispatching.set(prev)
            }
        }
        try {
            when {
                c.executor != null -> XposedHelpers.callMethod(c.executor, "execute", r)
                c.handler != null -> (c.handler as? Handler)?.post(r) ?: r.run()
                else -> mainHandler.post(r)
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------------------------------------------------------- 卫星镜像客户端

    private fun startFeed(pkg: String) {
        Thread({
            while (true) {
                var s: Socket? = null
                try {
                    s = Socket()
                    s.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 1200)
                    val out: OutputStream = s.getOutputStream()
                    out.write("{\"t\":\"HELLO\",\"pkg\":\"$pkg\"}\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                    val r = BufferedReader(InputStreamReader(s.inputStream))
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.contains("\"SAT_CLEAR\"")) {
                            // 接收端停止接收：清空卫星数据，目标 App 恢复系统原始行为
                            if (sats.isNotEmpty()) {
                                sats = emptyList()
                                dispatchAll()
                            }
                        } else if (line.contains("\"SAT\"")) {
                            handleSatLine(line)
                        }
                    }
                } catch (t: Throwable) {
                    // 连接被拒（GNSS Link 未开接收）是常态不刷日志；其它异常记下来方便排查
                    if (t !is java.net.ConnectException) {
                        XposedBridge.log("$TAG: feed error ${t.javaClass.simpleName}: ${t.message}")
                    }
                } finally {
                    try {
                        s?.close()
                    } catch (_: Throwable) {
                    }
                }
                // 断开时不要立刻清空卫星数据（否则重连的 1.5 秒里 GPS Test 会闪回真实 GPS 卫星）；
                // 只有持续断开超过 STALE_MS 且没收到新数据，才清掉并恢复真实卫星显示
                if (sats.isNotEmpty() && System.currentTimeMillis() - lastSatDataAt > STALE_MS) {
                    sats = emptyList()
                    dispatchAll()
                }
                try {
                    Thread.sleep(RECONNECT_DELAY_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "gnsslink-sat-feed").apply {
            isDaemon = true
            start()
        }
    }

    /** 解析一行 T_SAT JSON（与 SatWire.encode 的 s 数组格式一致） */
    private fun handleSatLine(line: String) {
        val list = try {
            val o = JSONObject(line)
            val arr = o.optJSONArray("s") ?: return
            val out = ArrayList<Sat>(arr.length())
            for (i in 0 until arr.length()) {
                val e = arr.optJSONArray(i) ?: continue
                out.add(
                    Sat(
                        svid = e.optInt(0),
                        constellation = e.optInt(1),
                        cn0 = e.optDouble(2, 0.0).toFloat(),
                        freqHz = (e.optDouble(3, 0.0) * 1e6).toFloat(),
                        used = e.optInt(4, 0) == 1,
                        elevation = e.optDouble(5, 0.0).toFloat(),
                        azimuth = e.optDouble(6, 0.0).toFloat()
                    )
                )
            }
            out
        } catch (_: Throwable) {
            return
        }
        sats = list
        lastSatDataAt = System.currentTimeMillis()
        try {
            dispatchAll()
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: dispatch failed: ${t.message}")
        }
    }

    // ---------------------------------------------------------------- 工具

    /** 遍历类本身及所有父类的声明方法（个别 ROM 把 registerGnssStatusCallback 放在父类/实现类） */
    private fun allDeclaredMethods(cls: Class<*>): List<Method> {
        val out = ArrayList<Method>()
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            try {
                out.addAll(c.declaredMethods)
            } catch (_: Throwable) {
            }
            c = c.superclass
        }
        return out
    }

    /** Unsafe 不可用时的构造器兜底：选参数最少的构造器，用 0/false/空数组填充 */
    private fun allocateWithCtor(cls: Class<*>): Any {
        val ctors = cls.declaredConstructors.sortedBy { it.parameterTypes.size }
        for (ctor in ctors) {
            try {
                ctor.isAccessible = true
                val args = ctor.parameterTypes.map { t ->
                    when {
                        t == Int::class.javaPrimitiveType -> 0
                        t == Long::class.javaPrimitiveType -> 0L
                        t == Float::class.javaPrimitiveType -> 0f
                        t == Double::class.javaPrimitiveType -> 0.0
                        t == Boolean::class.javaPrimitiveType -> false
                        t == Short::class.javaPrimitiveType -> 0.toShort()
                        t == Byte::class.javaPrimitiveType -> 0.toByte()
                        t == Char::class.javaPrimitiveType -> '\u0000'
                        t.isArray -> java.lang.reflect.Array.newInstance(t.componentType, 0)
                        else -> throw IllegalArgumentException("unsupported ctor param $t")
                    }
                }.toTypedArray()
                return ctor.newInstance(*args)
            } catch (_: Throwable) {
            }
        }
        throw IllegalStateException("no usable GnssStatus constructor")
    }

    /** 用 sun.misc.Unsafe.allocateInstance 造一个不跑构造器的 GnssStatus 空壳（所有 getter 已被 hook） */
    private fun allocateWithoutCtor(cls: Class<*>): Any {
        val f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        f.isAccessible = true
        val unsafe = f.get(null)
        val m = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        return m.invoke(unsafe, cls) ?: throw IllegalStateException("allocateInstance returned null")
    }
}
