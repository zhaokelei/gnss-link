#!/usr/bin/env python3
"""
跨实现协议验证工具。

目的：本机是 Windows，跑不了 iOS 也跑不了安卓 BLE 硬件。
这里用 Python 严格按两端源码的分片规则各实现一遍，交叉验证，
并为 Kotlin 单测生成真实分片包，让安卓的真实解析代码去消费它。

规则来源（逐行核对过的源码）：
- iOS 发送端分片：GNSSLink/Core/BleLink.swift:256-277  fragment()
- iOS 接收端重组：GNSSLink/Core/LinkReceiver.swift:447-475 handleBlePacket()
- 安卓编解码：gpslink/app/src/main/java/top/wxip/gpslink/transport/BleCodec.kt
- 两端分片头一致：3 字节 [frameId][index][total]
"""

import json
import sys

HEADER = 3


# ---------------------------------------------------------------- iOS 发送端

def ios_fragment(data: bytes, frame_id: int, limit: int) -> list[bytes]:
    """复刻 BleLink.swift 的 fragment()：chunk = max(1, limit - 3)"""
    chunk = max(1, limit - HEADER)
    total = (len(data) + chunk - 1) // chunk
    if total <= 0 or total > 255:
        return []
    packets = []
    for index in range(total):
        start = index * chunk
        end = min(start + chunk, len(data))
        packets.append(bytes([frame_id & 0xFF, index, total]) + data[start:end])
    return packets


def ios_receive(data: bytes, limit: int) -> bytes:
    """复刻 iOS 接收端 handleBlePacket 的单片处理，返回 payload"""
    assert len(data) > HEADER, "包头不完整"
    packet_id = data[0]
    index = data[1]
    total = data[2]
    assert total > 0, "total 必须 > 0"
    payload = data[HEADER:]
    # 单测里只验证单片 payload 的长度上限是否符合 MTU 预期
    assert len(payload) <= limit - HEADER, f"payload {len(payload)} 超过上限 {limit - HEADER}"
    return payload


def reassemble(packets: list[bytes]) -> bytes:
    """复刻两端一致的重组逻辑（按 frameId 分桶，收齐按 index 拼）"""
    buckets: dict[int, dict[int, bytes]] = {}
    for p in packets:
        if len(p) <= HEADER:
            continue
        fid, index, total = p[0], p[1], p[2]
        payload = p[HEADER:]
        if total == 1:
            return payload
        bucket = buckets.setdefault(fid, {})
        bucket[index] = payload
        if len(bucket) == total:
            return b"".join(bucket[i] for i in range(total))
        if len(buckets) > 8:
            buckets.clear()
    return b""


# ---------------------------------------------------------------- 安卓侧对拍

def android_chunk(mtu: int) -> int:
    """复刻 BleCodec 调用方：chunk = mtu - 3(ATT) - 3(分片头)"""
    return max(1, mtu - HEADER * 2)


def long_frame(sid: str = "8888", seq: int = 13) -> bytes:
    """更长的帧：坐标保留更多小数位，MTU185 下会切成 2 片，用于覆盖多片路径"""
    obj = {
        "v": 1, "t": "LOC", "sid": sid, "seq": seq,
        "lat": 39.908692123456789, "lon": 116.397476912345678,
        "alt": 45.23456789, "acc": 8.123456789, "spd": 0.123456789,
        "brg": 359.999999, "vacc": 3.12345, "sacc": 0.54321,
        "bacc": 1.23456, "tms": 1796000000000, "age": 120,
    }
    return json.dumps(obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def sample_frame(sid: str = "8888", seq: int = 12) -> bytes:
    """按 LocationFrame.jsonData 的 15 个字段构造一帧 LOC"""
    obj = {
        "v": 1,
        "t": "LOC",
        "sid": sid,
        "seq": seq,
        "lat": 39.9086921,
        "lon": 116.3974769,
        "alt": 45.2,
        "acc": 8.0,
        "spd": 0.0,
        "brg": 0.0,
        "vacc": 3.0,
        "sacc": 0.5,
        "bacc": 0.0,
        "tms": 1796000000000,
        "age": 120,
    }
    # Swift 的 JSONSerialization 不排字段顺序，这里保持紧凑输出
    return json.dumps(obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def hex_dump(name: str, data: bytes) -> str:
    parts = [f"0x{b:02X}.toByte()" for b in data]
    return f"        val {name} = byteArrayOf({', '.join(parts)})"


# ---------------------------------------------------------------- 测试用例

def check_one(label: str, fn):
    try:
        fn()
        print(f"  PASS  {label}")
        return True
    except AssertionError as e:
        print(f"  FAIL  {label}: {e}")
        return False


def main() -> int:
    frame = sample_frame()
    print(f"样本帧 {len(frame)} 字节，15 字段")
    failures = 0

    print("\n[1] 分片规则：MTU 23（未协商）与 MTU 185（iOS 典型值）")
    for mtu in (23, 185):
        limit = mtu - 3
        packets = ios_fragment(frame, 7, limit)
        chunk = max(1, limit - HEADER)
        expect = (len(frame) + chunk - 1) // chunk
        failures += not check_one(
            f"MTU{mtu} 切成 {len(packets)} 片（期望 {expect}）",
            lambda: (_ for _ in ()).throw(AssertionError("片数不符")) if len(packets) != expect else None,
        )
        failures += not check_one(
            f"MTU{mtu} 重组还原原始 JSON",
            lambda: (_ for _ in ()).throw(AssertionError("重组结果不一致"))
            if reassemble(packets) != frame else None,
        )
        # 每片总长不得超过 limit
        failures += not check_one(
            f"MTU{mtu} 每片总长 ≤ {limit}",
            lambda: (_ for _ in ()).throw(AssertionError("存在超长分片"))
            if any(len(p) > limit for p in packets) else None,
        )

    print("\n[2] 分片头正确性（frameId / index / total）")
    pkts = ios_fragment(frame, 12, 182)
    total = pkts[0][2]
    failures += not check_one(
        "frameId 一致", lambda: None if all(p[0] == 12 for p in pkts) else (_ for _ in ()).throw(AssertionError())
    )
    failures += not check_one(
        "index 递增", lambda: None if [p[1] for p in pkts] == list(range(total)) else (_ for _ in ()).throw(AssertionError())
    )
    failures += not check_one(
        "total 一致", lambda: None if all(p[2] == total for p in pkts) else (_ for _ in ()).throw(AssertionError())
    )

    print("\n[3] 乱序与丢片")
    failures += not check_one(
        "倒序到达仍能还原",
        lambda: None if reassemble(list(reversed(pkts))) == frame else (_ for _ in ()).throw(AssertionError()),
    )
    failures += not check_one(
        "缺一片则不出半截数据",
        lambda: None if reassemble(pkts[:-1]) == b"" else (_ for _ in ()).throw(AssertionError()),
    )

    print("\n[4] 安卓 chunk 计算与 iOS 是否等价")
    for mtu in (23, 185):
        ios_limit = mtu - 3
        a = android_chunk(mtu)
        i = max(1, ios_limit - HEADER)
        failures += not check_one(
            f"MTU{mtu} 安卓 chunk={a} vs iOS chunk={i}",
            lambda: (_ for _ in ()).throw(AssertionError("两端 chunk 不一致")) if a != i else None,
        )

    print("\n[5] 15 个字段完整性（iOS 编码 / 安卓 fromJson 读取）")
    obj = json.loads(frame)
    expect_keys = ["v", "t", "sid", "seq", "lat", "lon", "alt", "acc",
                   "spd", "brg", "vacc", "sacc", "bacc", "tms", "age"]
    failures += not check_one(
        "字段名与数量一致",
        lambda: None if list(obj.keys()) == expect_keys else (_ for _ in ()).throw(
            AssertionError(f"实际 {list(obj.keys())}")),
    )
    android_reads = {"lat": "lat", "lon": "lon", "alt": "alt", "acc": "acc", "spd": "spd",
                     "brg": "brg", "vacc": "vacc", "sacc": "sacc", "bacc": "bacc",
                     "tms": "tms", "age": "age"}
    failures += not check_one(
        "安卓 fromJson 读取的键都存在",
        lambda: None if all(k in obj for k in android_reads) else (_ for _ in ()).throw(
            AssertionError(f"缺失 {[k for k in android_reads if k not in obj]}")),
    )

    print("\n[6] 生成 Kotlin 测试用的真实分片（供跨实现验证）")
    kotlin_packets = ios_fragment(frame, 7, 182)
    print(f"  MTU185 -> {len(kotlin_packets)} 片")
    print("\n    // 由 tools/proto-verify/verify.py 生成，勿手改")
    print(hex_dump("fullFrame", frame))
    for i, p in enumerate(kotlin_packets):
        print(hex_dump(f"packet{i}", p))

    # 导出给 Kotlin 单测消费：第一行原始 JSON，之后每行一个分片 hex
    lf = long_frame()
    lp = ios_fragment(lf, 13, 182)
    import os
    out = os.path.join(
        os.path.dirname(__file__), "..", "..",
        "gpslink", "app", "src", "test", "resources", "ios_ble_packets.txt"
    )
    out = os.path.normpath(out)
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "w", encoding="utf-8", newline="\n") as f:
        f.write(lf.decode("utf-8") + "\n")
        for pk in lp:
            f.write(pk.hex() + "\n")
    print(f"\n[7] 导出跨实现测试数据 -> {out}")
    print(f"  长帧 {len(lf)} 字节，MTU185 切成 {len(lp)} 片")

    print(f"\n结果：{'全部通过' if failures == 0 else f'{failures} 项失败'}")
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
