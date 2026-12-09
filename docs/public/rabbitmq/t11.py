"""专题 11 实验：溢出策略、积压 100 万条时两种队列的内存与磁盘、内存 / 磁盘告警阻塞发布者、混用连接在告警时的表现、
流控（flow）状态、单队列与多队列吞吐、消费者跟不上时的信号。
RabbitMQ 4.4.1 + pika 1.5，单节点。名称与数据均为虚构。会删除并重建以 t11. 开头的测试队列；memalarm / diskalarm / sameconn 会临时修改内存水位或磁盘下限，结束时恢复默认值
（diskalarm 把下限设为 1000 GB，可用空间更大的机器上请改大）。
用法：python3 t11.py overflow|backlog|memalarm|diskalarm|flow|shard|sameconn|consumer
本地复现：先 docker 起 broker（见笔记"本地复现"），再设环境变量：
  RMQCTL="docker exec rmq rabbitmqctl"  RMQDIAG="docker exec rmq rabbitmq-diagnostics"
  RMQDU="docker exec rmq du -sb"  RMQDATA=/var/lib/rabbitmq/mnesia/rabbit@<容器主机名>"""
import json, os, shlex, subprocess, sys, time, warnings
warnings.filterwarnings("ignore", category=DeprecationWarning)   # pika 1.5 提示 BlockingConnection 将在 2.0 移除，不影响实验
import pika

SB = "/tmp/rmq/rabbitmq_server-4.4.1/sbin/"
CTL = shlex.split(os.environ.get("RMQCTL", SB + "rabbitmqctl"))
DIAG = shlex.split(os.environ.get("RMQDIAG", SB + "rabbitmq-diagnostics"))
DU = shlex.split(os.environ.get("RMQDU", "du -sb"))
DATA = os.environ.get("RMQDATA", "/tmp/rmq/rabbitmq_server-4.4.1/var/lib/rabbitmq/mnesia/rabbit@vm")
PERSIST = pika.BasicProperties(delivery_mode=2)


def ctl(*args):
    return subprocess.run([*CTL, "-q", *args], capture_output=True, text=True).stdout.rstrip()


def diag(*args):
    return subprocess.run([*DIAG, "-q", *args], capture_output=True, text=True).stdout.rstrip()


def conn(**kw):
    return pika.BlockingConnection(pika.ConnectionParameters("localhost", **kw))


def qinfo(name, *cols):
    for line in ctl("list_queues", "name", *cols).splitlines():
        f = line.split("\t")
        if f[0] == name:
            return f[1:]


def fresh_queue(ch, name, **args):
    ch.queue_delete(name)
    ch.queue_declare(name, durable=True, arguments=args or None)


def reading(i, pad=0):
    return json.dumps({"meter": f"m{i % 1000}", "seq": i, "energy_kwh": 1000 + i / 10, "pad": "x" * pad})


def node_mem_mb():
    """Erlang 虚拟机已分配给各进程 / ETS / 二进制等的内存（erlang:memory(total)）。"""
    out = ctl("eval", "erlang:memory(total).")
    return int(out) / 1e6 if out.isdigit() else float("nan")


def rss_mb():
    """内存告警比较用的口径：默认策略 rss，即操作系统报告的进程常驻内存。"""
    out = ctl("eval", "vm_memory_monitor:get_process_memory().")
    return int(out) / 1e6 if out.isdigit() else float("nan")


def disk_mb(sub=""):
    """数据目录（或其子目录：classic 队列的消息在 msg_stores，quorum 队列的 WAL 和段文件在 quorum）占用的字节数。"""
    out = subprocess.run([*DU, DATA + ("/" + sub if sub else "")], capture_output=True, text=True).stdout.split()
    return int(out[0]) / 1e6 if out else float("nan")


# ---------- 1. 溢出策略 ----------
def overflow():
    """队列长度上限 5，依次发布 seq 1～8（开 confirm），看谁被 ack / nack、队列里剩谁、谁进了死信。"""
    c = conn()
    setup = c.channel()
    setup.exchange_delete("t11.dlx")
    setup.exchange_declare("t11.dlx", "fanout", durable=True)
    fresh_queue(setup, "t11.dlq")
    setup.queue_bind("t11.dlq", "t11.dlx")
    for qtype in ("classic", "quorum"):
        for ov in ("drop-head", "reject-publish", "reject-publish-dlx"):
            name = f"t11.ov.{qtype}.{ov}"
            ch = c.channel()
            ch.queue_delete(name)
            try:
                ch.queue_declare(name, durable=True, arguments={"x-queue-type": qtype, "x-max-length": 5,
                                                               "x-overflow": ov, "x-dead-letter-exchange": "t11.dlx"})
            except pika.exceptions.ChannelClosedByBroker as e:
                print(f"{qtype:7s} {ov:18s}：声明失败 {e.reply_code} {e.reply_text[:90]}")
                continue
            ch.confirm_delivery()
            acked, nacked = [], []
            for i in range(1, 9):
                try:
                    ch.basic_publish("", name, json.dumps({"seq": i}), PERSIST)
                    acked.append(i)
                except pika.exceptions.NackError:
                    nacked.append(i)
            time.sleep(0.5)
            left = []
            while (m := ch.basic_get(name, auto_ack=True))[0]:
                left.append(json.loads(m[2])["seq"])
            dead = []
            while (m := ch.basic_get("t11.dlq", auto_ack=True))[0]:
                dead.append(json.loads(m[2])["seq"])
            print(f"{qtype:7s} {ov:18s}：ack {acked}，nack {nacked}；队列里剩 {left}；进了死信 {dead}")
            ch.close()
    # 未确认的消息不算长度
    for qtype in ("classic", "quorum"):
        ch = c.channel()
        name = f"t11.ov.unacked.{qtype}"
        fresh_queue(ch, name, **{"x-queue-type": qtype, "x-max-length": 3, "x-overflow": "reject-publish"})
        ch.confirm_delivery()
        for i in range(1, 4):
            ch.basic_publish("", name, json.dumps({"seq": i}), PERSIST)
        for _ in range(3):
            ch.basic_get(name)                         # 取出但不确认：3 条变成 unacked
        ok = []
        for i in range(4, 7):
            try:
                ch.basic_publish("", name, json.dumps({"seq": i}), PERSIST)
                ok.append(i)
            except pika.exceptions.NackError:
                pass
        c.sleep(6)
        print(f"{qtype:7s} 上限 3：先发 1～3 并取出不确认，再发 4～6 → 被 ack 的 {ok}；"
              f"队列 ready / unacked = {qinfo(name, 'messages_ready', 'messages_unacknowledged')}")
        ch.close()
        c.channel().queue_delete(name)
    c.close()


# ---------- 2. 积压 100 万条 ----------
def backlog():
    n = int(os.environ.get("T11_N", "1000000"))
    marks = [n // 4 * k for k in (1, 2, 3, 4)]
    c = conn()
    ch = c.channel()
    for qtype in ("classic", "quorum"):
        q = f"t11.backlog.{qtype}"
        fresh_queue(ch, q, **{"x-queue-type": qtype})
        sub = "msg_stores" if qtype == "classic" else "quorum"
        c.sleep(6)
        base_mem, base_disk = node_mem_mb(), disk_mb(sub)
        print(f"== {qtype} 队列：发布 {n:,} 条约 200 B 的持久消息，没有消费者"
              f"（起点：Erlang 已分配 {base_mem:.0f} MB，告警口径 RSS {rss_mb():.0f} MB）")
        t0 = time.perf_counter()
        pub_time = 0.0
        sent = 0
        for mark in marks:
            t1 = time.perf_counter()
            while sent < mark:
                sent += 1
                ch.basic_publish("", q, reading(sent, 80), PERSIST)
            pub_time += time.perf_counter() - t1
            c.sleep(6)                           # 等队列把写缓冲写完、统计刷新
            msgs, qmem = qinfo(q, "messages", "memory")
            print(f"   已发 {sent:>9,}：队列 {int(msgs):>9,} 条；队列进程 {int(qmem) / 1e6:5.1f} MB；"
                  f"Erlang 已分配 +{node_mem_mb() - base_mem:4.0f} MB；RSS {rss_mb():5.0f} MB；{sub} 目录 +{disk_mb(sub) - base_disk:4.0f} MB")
        print(f"   发布速度（不含等待）：{n / pub_time:,.0f} 条/秒")
        top = [l.strip() for l in diag("memory_breakdown", "--unit", "mb").splitlines()][:4]
        print("   memory_breakdown 前几项：", " | ".join(top))
        # 排空
        ch.basic_qos(prefetch_count=2000)
        got = [0]
        t1 = time.perf_counter()

        def cb(chan, m, props, b):
            got[0] += 1
            if got[0] % 1000 == 0:
                chan.basic_ack(m.delivery_tag, multiple=True)
        tag = ch.basic_consume(q, cb)
        while got[0] < n:
            c.process_data_events(time_limit=0.1)
        ch.basic_cancel(tag)
        print(f"   消费完 {n:,} 条用时 {time.perf_counter() - t1:.1f} s（{n / (time.perf_counter() - t1):,.0f} 条/秒）")
        for wait in (6, 30):
            c.sleep(wait)
            msgs, qmem = qinfo(q, "messages", "memory")
            print(f"   消费完再等 {wait:>2} s：队列 {msgs} 条；队列进程 {int(qmem) / 1e6:.1f} MB；"
                  f"Erlang 已分配 +{node_mem_mb() - base_mem:.0f} MB；RSS {rss_mb():.0f} MB；{sub} 目录 +{disk_mb(sub) - base_disk:.0f} MB")
        ch.queue_delete(q)
    c.close()


# ---------- 3、4. 资源告警 ----------
def _pub(queue, name, t0, secs, confirm):
    """子进程：每 0.5 秒发 1 条。confirm=1 时每条都等 confirm（看卡多久）；confirm=0 时不等，空闲时处理通知（看通知何时到）。"""
    c = conn()
    t0 = float(t0)
    say = lambda s: print(f"{time.time() - t0:5.2f}\t{name}\t{s}", flush=True)
    c.add_on_connection_blocked_callback(lambda *a: say("收到 connection.blocked 通知"))
    c.add_on_connection_unblocked_callback(lambda *a: say("收到 connection.unblocked 通知"))
    ch = c.channel()
    if confirm == "1":
        ch.confirm_delivery()
    i = 0
    while time.time() - t0 < float(secs):
        i += 1
        t1 = time.time()
        ch.basic_publish("", queue, json.dumps({"seq": i, "from": name}), PERSIST)
        waited = time.time() - t1
        if confirm == "1":
            say(f"第 {i} 条已确认" + (f"（等了 {waited:.1f} s）" if waited > 0.5 else ""))
        c.sleep(0.5)
    c.close()


def _con(queue, name, t0, secs):
    """子进程：只消费的连接，每秒处理 1 条。"""
    c = conn()
    t0 = float(t0)
    ch = c.channel()
    ch.basic_qos(prefetch_count=1)
    end = time.time() + float(secs) - (time.time() - t0)
    for m, props, b in ch.consume(queue, inactivity_timeout=0.2):
        if time.time() > end:
            break
        if m is None:
            continue
        d = json.loads(b)
        print(f"{time.time() - t0:5.2f}\t{name}\t收到 {d.get('from', '存量')} 的第 {d['seq']} 条", flush=True)
        c.sleep(1)
        ch.basic_ack(m.delivery_tag)
    c.close()


def _alarm(kind):
    c = conn()
    ch = c.channel()
    for q in ("t11.alarm.a", "t11.alarm.b"):
        fresh_queue(ch, q)
    for i in range(1, 11):
        ch.basic_publish("", "t11.alarm.b", json.dumps({"seq": i}), PERSIST)
    c.close()
    t0 = time.time()
    secs = 11 if kind == "mem" else 20
    procs = [subprocess.Popen([sys.executable, __file__, "_pub", "t11.alarm.a", "发布者A", str(t0), str(secs), "1"], stdout=subprocess.PIPE, text=True),
             subprocess.Popen([sys.executable, __file__, "_pub", "t11.alarm.b", "发布者B", str(t0), str(secs), "0"], stdout=subprocess.PIPE, text=True),
             subprocess.Popen([sys.executable, __file__, "_con", "t11.alarm.b", "消费者", str(t0), str(secs)], stdout=subprocess.PIPE, text=True)]
    lines = []
    say = lambda s: lines.append(f"{time.time() - t0:5.2f}\t（运维）\t{s}")
    time.sleep(t0 + 2 - time.time())
    if kind == "mem":
        ctl("set_vm_memory_high_watermark", "absolute", "50MB")
        say("把内存水位设为 50 MB（低于节点当前用量）")
    else:
        ctl("set_disk_free_limit", "1000GB")
        say("把磁盘下限设为 1000 GB（高于可用空间）")
    for _ in range(30):                                   # 磁盘检查间隔最长 10 秒，等告警出现
        a = " ".join(diag("alarms").split())
        if "no alarms" not in a:
            break
        time.sleep(0.5)
    say("告警：" + a)
    states = [l.split("\t")[-1] for l in ctl("list_connections", "name", "state").splitlines()[1:]]
    say("list_connections 的 state：" + "、".join(sorted(states)))
    time.sleep(2)
    if kind == "mem":
        ctl("set_vm_memory_high_watermark", "0.6")
        say("内存水位恢复为默认的 0.6")
    else:
        ctl("set_disk_free_limit", "50000000")
        say("磁盘下限恢复为默认的 50000000 字节")
    for p in procs:
        out, _ = p.communicate()
        lines += [l for l in out.splitlines() if l]
    for l in sorted(lines, key=lambda s: float(s.split("\t")[0])):
        t, who, what = l.split("\t", 2)
        print(f"[{float(t):5.2f}s] {who}：{what}")


def memalarm():
    _alarm("mem")


def diskalarm():
    _alarm("disk")


# ---------- 5. 流控：连接进入 flow 状态 ----------
def _flood(queue, secs, size):
    c = conn()
    ch = c.channel()
    body = "x" * int(size)
    end = time.time() + float(secs)
    while time.time() < end:
        ch.basic_publish("", queue, body, PERSIST)
    c.close()


def flow():
    """3 个发布者不等 confirm、不停地发 1 KB 持久消息 15 秒；期间反复看这 3 条连接的 state。
    注意：broker 忙时 rabbitmqctl 一次要几秒，所以采样次数不多，每次采样都打印出来。"""
    c = conn()
    ch = c.channel()
    me = set(l.split("\t")[0] for l in ctl("list_connections", "name").splitlines()[1:])   # 控制连接自己，排除
    for qtype in ("classic", "quorum"):
        q = f"t11.flow.{qtype}"
        fresh_queue(ch, q, **{"x-queue-type": qtype})
        t0 = time.time()
        procs = [subprocess.Popen([sys.executable, __file__, "_flood", q, "15", "1024"]) for _ in range(3)]
        time.sleep(1)
        while any(p.poll() is None for p in procs):
            rows = [l.split("\t") for l in ctl("list_connections", "name", "state").splitlines()[1:]]
            sts = [r[-1] for r in rows if r[0] not in me]
            qst = qinfo(q, "state")                        # 4.4.1 的 list_channels 已不支持 state 列，只能看连接和队列
            if sts:
                print(f"  {qtype} {time.time() - t0:5.1f}s 发布连接的 state：{'、'.join(sts)}；队列的 state：{qst[0] if qst else '?'}", flush=True)
        c.sleep(6)
        n = int(qinfo(q, "messages")[0])
        print(f"{qtype}：15 秒共收到 {n:,} 条，约 {n / 15:,.0f} 条/秒")
        ch.queue_delete(q)
    c.close()


def shard():
    """同样 3 个发布者不等 confirm 发 15 秒，对比"都发进 1 个队列"和"各发 1 个队列（3 个队列）"的总速度。"""
    c = conn()
    ch = c.channel()
    for qtype in ("classic", "quorum"):
        for nq in (1, 3):
            qs = [f"t11.shard.{qtype}.{i}" for i in range(nq)]
            for q in qs:
                fresh_queue(ch, q, **{"x-queue-type": qtype})
            procs = [subprocess.Popen([sys.executable, __file__, "_flood", qs[i % nq], "15", "1024"]) for i in range(3)]
            for p in procs:
                p.wait()
            c.sleep(6)
            n = sum(int(qinfo(q, "messages")[0]) for q in qs)
            print(f"{qtype}，3 个发布者 → {nq} 个队列：15 秒共 {n:,} 条，约 {n / 15:,.0f} 条/秒")
            for q in qs:
                ch.queue_delete(q)
    c.close()


def sameconn():
    """一条连接上既发布又消费（像 Spring Boot 默认的单个 CachingConnectionFactory），另一条连接只消费，对照内存告警期间谁还能收到消息。"""
    c = conn()
    setup = c.channel()
    for q in ("t11.same.mixed", "t11.same.pure", "t11.same.out"):
        fresh_queue(setup, q)
    for q in ("t11.same.mixed", "t11.same.pure"):
        for i in range(1, 21):
            setup.basic_publish("", q, json.dumps({"seq": i}), PERSIST)
    c2 = conn()                                            # 只消费的连接
    t0 = time.time()
    log = []
    say = lambda who, s: log.append((time.time() - t0, who, s))
    ch_pub = c.channel()                                   # 同一条连接上的发布 channel
    ch_con = c.channel()                                   # 同一条连接上的消费 channel
    ch_con.basic_qos(prefetch_count=1)
    ch_pure = c2.channel()
    ch_pure.basic_qos(prefetch_count=1)
    last = {"混用连接的消费者": 0.0, "独立连接的消费者": 0.0}
    pending = []

    def handler(name, chan):
        def cb(ch, m, props, b):
            say(name, f"收到第 {json.loads(b)['seq']} 条")
            pending.append((name, chan, m.delivery_tag, time.time()))
        return cb
    ch_con.basic_consume("t11.same.mixed", handler("混用连接的消费者", ch_con))
    ch_pure.basic_consume("t11.same.pure", handler("独立连接的消费者", ch_pure))
    i, next_pub, phase = 0, 0.0, 0
    while time.time() - t0 < 12:
        now = time.time() - t0
        if now >= next_pub:
            i += 1
            ch_pub.basic_publish("", "t11.same.out", json.dumps({"seq": i}), PERSIST)   # 不等 confirm
            next_pub += 0.5
        if phase == 0 and now >= 2.5:
            ctl("set_vm_memory_high_watermark", "absolute", "50MB")
            say("（运维）", "把内存水位设为 50 MB")
            phase = 1
        if phase == 1 and now >= 5.5:
            st = [l.split("\t")[-1] for l in ctl("list_connections", "name", "state").splitlines()[1:]]
            say("（运维）", "list_connections 的 state：" + "、".join(st))
            phase = 2
        if phase == 2 and now >= 8.5:
            ctl("set_vm_memory_high_watermark", "0.6")
            say("（运维）", "内存水位恢复为 0.6")
            phase = 3
        for item in list(pending):                         # 每条消息处理 1 秒后 ack
            name, chan, tag, ts = item
            if time.time() - ts >= 1:
                chan.basic_ack(tag)
                pending.remove(item)
        c.process_data_events(time_limit=0.02)
        c2.process_data_events(time_limit=0.02)
    for at, who, s in sorted(log):
        print(f"[{at:5.2f}s] {who}：{s}")
    c2.close()
    c.close()
    c3 = conn()
    ch3 = c3.channel()
    for q in ("t11.same.mixed", "t11.same.pure", "t11.same.out"):
        ch3.queue_delete(q)
    c3.close()


# ---------- 6. 消费者跟不上 ----------
def _slow(queue, secs, ms, prefetch):
    c = conn()
    ch = c.channel()
    ch.basic_qos(prefetch_count=int(prefetch))
    end = time.time() + float(secs)
    for m, props, b in ch.consume(queue, inactivity_timeout=0.1):
        if time.time() > end:
            break
        if m is None:
            continue
        if float(ms):
            time.sleep(float(ms) / 1000)
        ch.basic_ack(m.delivery_tag)
    c.close()


def consumer():
    """发布者约每秒 150 条，连发 12 秒；三种消费方：1 个慢消费者（每条 20 ms，约 50 条/秒）、4 个慢消费者、1 个快消费者。
    prefetch 都是 10。每 4 秒看一次队列的几个数字（统计有几秒延迟，看趋势即可）。"""
    c = conn()
    ch = c.channel()
    cases = [("classic", "1 个慢消费者", 20, 1), ("classic", "4 个慢消费者", 20, 4), ("classic", "1 个快消费者", 0, 1),
             ("quorum", "1 个慢消费者", 20, 1), ("quorum", "1 个快消费者", 0, 1)]
    for qtype, label, ms, n in cases:
        q = f"t11.consumer.{qtype}"
        fresh_queue(ch, q, **{"x-queue-type": qtype})
        ps = [subprocess.Popen([sys.executable, __file__, "_slow", q, "22", str(ms), "10"]) for _ in range(n)]
        c.sleep(1.5)
        print(f"{qtype} 队列，{label}：")
        t1 = time.perf_counter()
        i, nxt = 0, 4
        while time.perf_counter() - t1 < 12.05:
            i += 1
            ch.basic_publish("", q, reading(i), PERSIST)
            c.sleep(0.0055)
            if time.perf_counter() - t1 >= nxt:
                cols = qinfo(q, "messages_ready", "messages_unacknowledged", "consumers", "consumer_capacity")
                print(f"  {nxt:2d}s 已发 {i:5d} 条 → ready {cols[0]:>5}  unacked {cols[1]:>3}  consumers {cols[2]}  consumer_capacity {cols[3]}", flush=True)
                nxt += 4
        for p in ps:
            p.kill()
        c.sleep(0.5)
        ch.queue_delete(q)
    c.close()


if __name__ == "__main__":
    internal = {"_pub": _pub, "_con": _con, "_flood": _flood, "_slow": _slow}
    if len(sys.argv) > 1 and sys.argv[1] in internal:
        internal[sys.argv[1]](*sys.argv[2:])
        sys.exit()
    modes = {"overflow": overflow, "backlog": backlog, "memalarm": memalarm, "diskalarm": diskalarm, "flow": flow, "shard": shard, "sameconn": sameconn, "consumer": consumer}
    if len(sys.argv) < 2 or sys.argv[1] not in modes:
        sys.exit(__doc__)
    modes[sys.argv[1]]()
