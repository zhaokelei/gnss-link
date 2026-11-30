# 互通验证报告 · 2026-11-30

> 目标：安卓 ↔ iOS 双向、iOS ↔ iOS 自身互通，覆盖局域网 UDP 与蓝牙 BLE 两条链路。
> 本报告只写**实测过什么、没测什么、为什么**，不做能力上的夸大。

---

## 一、目标矩阵与当前状态

| 方向 | 传输 | 实现位置 | 状态 |
|---|---|---|---|
| 安卓 → iOS | 局域网 UDP | 安卓 `SendService`（1.3.9 双向发现）+ iOS `LinkReceiver` udp 模式 | **协议层已实测通过**，真机需两台设备 |
| 安卓 → iOS | 蓝牙 BLE | 安卓 `BleClient.kt`（本轮新增）+ iOS `LinkReceiver` 外设模式 | **跨实现验证通过**，真机未测 |
| iOS → 安卓 | 局域网 UDP | iOS `UdpLink` + 安卓 `ReceiveService` | 协议层已实测通过 |
| iOS → 安卓 | 蓝牙 BLE | iOS `BleLink`（central）+ 安卓 `BleServer`（1.3.10） | 跨实现验证通过，真机未测 |
| iOS → iOS | 局域网 UDP | iOS `UdpLink` + `LinkReceiver` | **仅代码核对**，需两台 iPhone |
| iOS → iOS | 蓝牙 BLE | iOS `BleLink`（central）+ `LinkReceiver`（peripheral） | **仅代码核对**，需两台 iPhone |

角色分工（BLE 必须一端广播一端连接，不能搞反）：

| 场景 | peripheral（广播） | central（连接） |
|---|---|---|
| iOS 发 → 安卓收 | 安卓 `BleServer` | iOS `BleLink` |
| 安卓发 → iOS 收 | iOS `LinkReceiver` | 安卓 `BleClient` |

---

## 二、实测证据

### 2.1 跨实现 BLE 兼容（最强的一条）

方法：用 Python 严格按 iOS 源码规则造分片包（`BleLink.swift:256-277`、
`LinkReceiver.swift:447-475`），喂给安卓**真实**的 `BleCodec` 去重组和解析。
不是安卓自己造包自己解，是**按 Swift 逻辑算出来的字节**。

```bash
cd tools/proto-verify && python verify.py      # 16 项断言
cd gpslink && ./gradlew :app:testDebugUnitTest  # 18 个用例
```

| 测试 | 结果 |
|---|---|
| Python 协议对拍（分片片数、逐片长度上限、头字段、乱序、丢片、字段完整性） | 16/16 通过 |
| `IosCompatTest`：iOS 分片被安卓完整重组 | 5/5 通过 |
| ├ 两条分片拼回原始 JSON，逐字节相等 | ✓ |
| ├ 分片头 frameId/index/total 符合约定 | ✓ |
| ├ 重组后 `LocationFrame.fromJson` 解析出正确坐标（误差 < 1e-9） | ✓ |
| ├ 同一条帧，安卓与 iOS 切出的分片**逐字节一致** | ✓ |
| └ 大 MTU（238）下单包承载整帧 | ✓ |
| `BleCodecTest`（单包/多片/乱序/缺片/帧交错/残包/空包/丢弃统计） | 8/8 通过 |
| `BleClientTest`（无蓝牙时不崩、未连接写入安全、重复启停） | 3/3 通过 |
| `MainActivitySmokeTest`（启动、五页切换） | 2/2 通过 |
| **合计** | **18 个用例全过** |

分片大小对齐（两端必须一致，否则重组必失败）：

| MTU | 单包上限 | 安卓 chunk | iOS chunk | 一致 |
|---|---|---|---|---|
| 23 | 20 | 17 | 17 | ✓ |
| 185 | 182 | 179 | 179 | ✓ |

### 2.2 UDP 链路（真实 socket，本机回环实跑）

```bash
cd tools/proto-verify && python udp_test.py    # 14 项
```

| 验证项 | 结果 |
|---|---|
| WHO → HERE，且 HERE 带 `port`（安卓靠它定业务端口，缺了心跳会打到空气里） | ✓ |
| LOC → ACK，ACK 带回 `echo` 时间戳，RTT 可算（实测 1ms） | ✓ |
| 连续 21 帧，seq 严格递增无缺，坐标精度不丢 | ✓ |
| 房间码不匹配 → 回 BYE，且该帧不计入定位 | ✓ |
| 15 个字段与 `LocationFrame` 完全一致 | ✓ |
| 单帧 206 字节 ≤ 1400（iOS `maxPacket`） | ✓ |

### 2.3 发现流程（影响能不能"自动连上"）

| 端 | 行为 | 结论 |
|---|---|---|
| 安卓发送端 | 广播 `WHO`，或用户手填 IP | — |
| iOS 接收端 | 收到 `WHO` 回 `HERE`（`LinkReceiver.swift:277-285`） | 安卓能自动发现 iOS ✓ |
| iOS 接收端 | **不主动广播 FIND**（受 iOS multicast 限制） | iOS 作为发送端连 iOS 接收端时，**需要手填接收端 IP** |

---

## 三、本轮修掉的问题

| # | 问题 | 影响 | 处理 |
|---|---|---|---|
| 1 | `BleClient` 连接后连续调用 `requestMtu()` 和 `discoverServices()` | Android GATT 操作不能并发，第二个必然返回 false → **永远发现不了服务、连上即失败** | 改成 `requestMtu` → `onMtuChanged` → `discoverServices` → `onServicesDiscovered` → 订阅，全程串行 |
| 2 | 发送端此前被硬拦"不支持 BLE" | 安卓无法把定位发给 iPhone | 放开，并新增 `BleClient` 主动连接 |
| 3 | `BootReceiver` / `MainActivity` 的 `SendService.start` 参数变化 | 开机自启会静默失效 | 同步新签名 |

第 1 条是这轮最有价值的修复——不看代码只看日志的话，表现就是"连上了但一直搜不到服务"，很难定位。

---

## 四、没验证的部分（必须如实说明）

| 项 | 为什么没测 | 风险 |
|---|---|---|
| **真实 BLE 通路**（真机连真机） | 本机 Windows 无蓝牙适配器；Android 模拟器的 AEHD 硬件加速被系统拒绝（`ERROR_ACCESS_DENIED`），BLE 在模拟器里本来也不可用 | 中。协议已跨实现验证，剩下的风险在系统层（MTU 协商、订阅时序、部分车机屏蔽外设模式） |
| **iOS 编译与运行** | 本机无 Xcode / macOS | 中。iOS 侧代码一行未改，只做只读核对 |
| **iOS 接收端的系统定位注入** | 需要含 `packet-tunnel-provider` 权限的付费签名 + 配对，iOS 交接文档已把它列为**阻断项，从未真机跑通** | **高，但不是本次改动引入的**。我能确认的是"帧到达 → `LocationInjector.update(lat:lon:)` 被调用"，无法确认系统定位真的被替换 |
| **iOS → iOS** | 需要两台 iPhone | 中。代码上角色对称（一台 `BleLink` 当 central、一台 `LinkReceiver` 当 peripheral），UUID 与分片规则与安卓同一套，理论上成立 |

关于最后一条要特别提醒：**iOS 接收端的注入链路是 iOS 项目自己的历史遗留风险**，与这次互通改造无关。如果注入不通，定位帧其实已经收到了，只是进不了系统定位。

---

## 五、改动清单（本轮，未提交）

已在此前的提交里（1.3.10 / 1.3.11 / 1.3.12，**已推送**）：
- `transport/BleServer.kt`、`BleCodec.kt`（BLE 接收，1.3.10）
- `transport/BleClient.kt`（BLE 发送，1.3.12）
- `SendService.kt` / `ReceiveService.kt` 三态链路
- `MainActivity.kt` 链路选项与权限
- `AndroidManifest.xml` BLE 三个权限
- `docs/ios-receive-handoff.md`

**当前工作区未提交**（等你查看）：
```
M  gpslink/app/src/main/java/top/wxip/gpslink/transport/BleClient.kt   # GATT 串行修复
?? gpslink/app/src/test/java/top/wxip/gpslink/IosCompatTest.kt          # 跨实现兼容测试
?? gpslink/app/src/test/java/top/wxip/gpslink/transport/BleClientTest.kt
?? gpslink/app/src/test/resources/ios_ble_packets.txt                   # Python 生成的 iOS 分片
?? tools/proto-verify/                                                  # 验证脚本
```

> 注意：1.3.12 是在收到"不要提交 GitHub"之前推送的，那一次已经发出去了。
> 之后的改动（上面的工作区内容）没有推送。

---

## 六、真机联调建议顺序

1. **安卓 → iOS，UDP 先通**（最省事，不依赖蓝牙）
   iOS 开接收端 → 选局域网 → 安卓发送端填 iOS 的 IP 和 7007 → 看 iOS 帧数是否增长
2. **安卓 → iOS，BLE**
   iOS 开接收端 → 选蓝牙（应显示"蓝牙广播已开启"）→ 安卓发送端选"通用蓝牙" → 看安卓日志是否出现「蓝牙已连接：xxx」
3. **iOS → 安卓**（回归，之前验证过）
4. **iOS → iOS**（两台 iPhone，UDP 需手填 IP）

任何一步不通，先看 `BleServer` / `BleClient` 的日志标签，里面会打 MTU、连接、服务发现每一步。
