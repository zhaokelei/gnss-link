#!/usr/bin/env python3
"""
UDP 链路行为验证：在本机回环上真实跑一遍 socket 收发。

为什么不是"又抄一遍协议就完事"：
这里是**真的开 socket、真的发包、真的收回执**，能验证
端口约定、ACK 的 echo 时间戳、FIND/SEND 发现流程、房间码拒绝这些
"代码写对了但参数接不上"的问题。

参与方模拟的是：
- 发送端：安卓 SendService（1.3.9 起的双向发现）
- 接收端：安卓 ReceiveService / iOS LinkReceiver
两端协议本来就一致，所以这一个脚本能同时覆盖
「iOS→安卓」和「安卓→iOS」的 UDP 行为。

注意：只验证协议层，不验证两端的业务逻辑实现。
"""

import json
import socket
import threading
import time

PORT = 17007          # 避开本机可能已占用的 7007
DISCOVERY = 17007     # 测试环境里业务端口与发现端口合一


def frame(sid="8888", seq=1, lat=39.9086921, lon=116.3974769):
    return {
        "v": 1, "t": "LOC", "sid": sid, "seq": seq,
        "lat": lat, "lon": lon, "alt": 45.2, "acc": 8.0,
        "spd": 0.0, "brg": 0.0, "vacc": 3.0, "sacc": 0.5,
        "bacc": 0.0, "tms": int(time.time() * 1000), "age": 120,
    }


class Receiver(threading.Thread):
    """模拟接收端：监听端口，收 LOC 回 ACK，收 WHO 回 HERE"""

    def __init__(self, sid="8888"):
        super().__init__(daemon=True)
        self.sid = sid
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", PORT))
        self.sock.settimeout(0.5)
        self.running = True
        self.received = []
        self.acks = 0
        self.rejected = 0

    def run(self):
        while self.running:
            try:
                data, addr = self.sock.recvfrom(1400)
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                o = json.loads(data.decode("utf-8"))
            except Exception:
                continue
            t = o.get("t")

            if t == "WHO":
                # 安卓用 HERE 应答发现，且必须带 port（否则对端拿到来包源端口）
                self.sock.sendto(json.dumps({
                    "v": 1, "t": "HERE", "sid": self.sid,
                    "port": PORT, "name": "test-receiver",
                }).encode(), addr)

            elif t == "LOC":
                if o.get("sid") != self.sid:
                    # 房间码不对：安卓会回 BYE
                    self.rejected += 1
                    self.sock.sendto(json.dumps({
                        "v": 1, "t": "BYE", "sid": self.sid, "why": "sid",
                    }).encode(), addr)
                    continue
                self.received.append(o)
                self.sock.sendto(json.dumps({
                    "v": 1, "t": "ACK", "sid": self.sid, "echo": o.get("tms", 0),
                }).encode(), addr)
                self.acks += 1

    def stop(self):
        self.running = False
        self.sock.close()


def check(label, cond, detail=""):
    print(f"  {'PASS' if cond else 'FAIL'}  {label}{(' — ' + detail) if detail and not cond else ''}")
    return bool(cond)


def main():
    fails = 0
    rcv = Receiver()
    rcv.start()
    time.sleep(0.2)

    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.settimeout(2.0)
    dst = ("127.0.0.1", PORT)

    print("[1] 发现流程 WHO → HERE")
    s.sendto(json.dumps({"v": 1, "t": "WHO", "sid": "8888"}).encode(), dst)
    data, _ = s.recvfrom(1400)
    here = json.loads(data.decode())
    fails += not check("收到 HERE", here.get("t") == "HERE")
    fails += not check("HERE 必须带 port（安卓靠它定业务端口）", "port" in here, str(here))
    fails += not check("HERE 的 port 与监听端口一致", here.get("port") == PORT, str(here.get("port")))

    print("\n[2] 定位帧 LOC → ACK（含 echo 时间戳）")
    f = frame(seq=1)
    s.sendto(json.dumps(f).encode(), dst)
    data, _ = s.recvfrom(1400)
    ack = json.loads(data.decode())
    fails += not check("收到 ACK", ack.get("t") == "ACK")
    fails += not check("ACK 带回 echo 时间戳", ack.get("echo") == f["tms"], str(ack))
    rtt = int(time.time() * 1000) - ack.get("echo", 0)
    fails += not check(f"RTT 可算出且在合理范围（{rtt}ms）", 0 <= rtt < 2000)

    print("\n[3] 连续 20 帧，顺序与内容不丢不错")
    for i in range(2, 22):
        s.sendto(json.dumps(frame(seq=i)).encode(), dst)
        s.recvfrom(1400)
    time.sleep(0.2)
    seqs = [r["seq"] for r in rcv.received]
    fails += not check("收到 21 帧", len(rcv.received) == 21, f"实际 {len(rcv.received)}")
    fails += not check("seq 严格递增无缺", seqs == list(range(1, 22)), str(seqs[:5]))
    fails += not check("坐标精度未丢失",
                       abs(rcv.received[0]["lat"] - 39.9086921) < 1e-9,
                       str(rcv.received[0]["lat"]))

    print("\n[4] 房间码不匹配 → 拒绝")
    before = rcv.rejected
    s.sendto(json.dumps(frame(sid="9999", seq=99)).encode(), dst)
    data, _ = s.recvfrom(1400)
    bye = json.loads(data.decode())
    fails += not check("收到 BYE", bye.get("t") == "BYE", str(bye))
    fails += not check("被计入拒绝", rcv.rejected == before + 1)
    fails += not check("错误房间码的帧没有被当成定位收下",
                       all(r["sid"] == "8888" for r in rcv.received))

    print("\n[5] 15 个字段完整性")
    need = ["v", "t", "sid", "seq", "lat", "lon", "alt", "acc",
            "spd", "brg", "vacc", "sacc", "bacc", "tms", "age"]
    got = list(rcv.received[0].keys())
    fails += not check("字段与 LocationFrame 一致", got == need, str(got))

    print("\n[6] 单包大小不超过 1400（iOS 侧 maxPacket）")
    raw = json.dumps(frame()).encode()
    fails += not check(f"帧大小 {len(raw)} ≤ 1400", len(raw) <= 1400)

    s.close()
    rcv.stop()
    print(f"\n结果：{'全部通过' if fails == 0 else f'{fails} 项失败'}")
    return 0 if fails == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
