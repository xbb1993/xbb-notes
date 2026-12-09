"""专题 7 实验：quorum 队列的成员与状态、确认延迟、leader 宕机后的选举、少数派、内存、磁盘文件、投递次数上限
（RabbitMQ 4.4.1 三节点集群 + pika 1.5）。名称与数据均为虚构。
用法：python3 t07.py status|latency|failover [kill|pause]|minority|memory|files|poison
集群：本目录 cluster.sh 在单机起 r1@vm / r2@vm / r3@vm，AMQP 端口 5681 / 5682 / 5683（主机名须为 vm）。
本地复现：在一个 Linux 容器里跑 3 个节点和本脚本，步骤见笔记"本地复现"一节。"""
import json, os, subprocess, sys, threading, time, warnings
warnings.filterwarnings("ignore", category=DeprecationWarning)   # pika 1.5 提示 BlockingConnection 将在 2.0 移除，不影响实验
import pika

HERE = os.path.dirname(os.path.abspath(__file__))
CLUSTER = os.environ.get("CLUSTER", os.path.join(HERE, "cluster.sh"))
PORTS = {1: 5681, 2: 5682, 3: 5683}
Q = "meter.readings.qq"
PERSIST = pika.BasicProperties(delivery_mode=2)


def cl(*args):
    return subprocess.run([CLUSTER, *map(str, args)], capture_output=True, text=True).stdout.rstrip()


def conn(n, **kw):
    return pika.BlockingConnection(pika.ConnectionParameters("localhost", PORTS[n], **kw))


def reading(i, size=0):
    d = {"meter": "m1", "seq": i, "energy_kwh": round(1000 + i * 0.7, 1)}
    if size:
        d["pad"] = "x" * size
    return json.dumps(d)


def declare(n, name=Q, qtype="quorum", args=None):
    c = conn(n)
    ch = c.channel()
    ch.queue_delete(name)
    ch.queue_declare(name, durable=True, arguments={"x-queue-type": qtype, **(args or {})})
    c.close()


def qstatus(name=Q, via=1):
    """把 rabbitmq-queues quorum_status 的 JSON 输出整理成一张简表。"""
    out = cl("queues", via, "quorum_status", name, "--formatter", "json")
    try:
        rows = json.loads(out[out.index("["):])
    except ValueError:
        return out
    cols = ["Node Name", "Raft State", "Last Log Index", "Commit Index", "Term"]
    lines = ["  " + " | ".join(f"{c:<14}" for c in cols)]
    for r in rows:
        lines.append("  " + " | ".join(f"{str(r.get(c, '')):<14}" for c in cols))
    return "\n".join(lines)


def leader(name=Q, via=1):
    for line in cl("ctl", via, "-q", "list_queues", "name", "leader", "members", "online").splitlines():
        if line.startswith(name + "\t"):
            return line


def status():
    declare(1)                                            # 在 r1 上声明：默认 client-local，leader 放在 r1
    c = conn(1)
    ch = c.channel()
    ch.confirm_delivery()
    for i in range(1, 1001):
        ch.basic_publish("", Q, reading(i), PERSIST)
    c.close()
    print("list_queues（name leader members online）：")
    print("  ", leader())
    print("rabbitmq-queues quorum_status（节选列）：")
    print(qstatus())


def latency():
    n = 500
    for qtype in ("classic", "quorum"):
        declare(1, f"t7.lat.{qtype}", qtype)
        c = conn(1)
        ch = c.channel()
        ch.confirm_delivery()
        t0 = time.perf_counter()
        for i in range(n):
            ch.basic_publish("", f"t7.lat.{qtype}", reading(i), PERSIST)   # 每条都等 ack
        dt = time.perf_counter() - t0
        c.close()
        print(f"{qtype:>7} 队列（{'3 副本' if qtype == 'quorum' else '单副本'}）：逐条等 confirm 发 {n} 条，"
              f"平均 {dt / n * 1000:.2f} ms/条")


def failover(how="kill"):
    declare(1)                                            # leader 在 r1
    print("开始前：", leader(via=2))
    log, stop = [], threading.Event()

    def publisher():                                      # 生产者连在 r2 上，不连 leader 所在的节点
        c = conn(2)
        ch = c.channel()
        ch.confirm_delivery()
        i = 0
        while not stop.is_set():
            i += 1
            t = time.perf_counter()
            try:
                ch.basic_publish("", Q, reading(i), PERSIST)
                log.append((t, time.perf_counter(), i, "ack"))
            except pika.exceptions.NackError:
                log.append((t, time.perf_counter(), i, "nack"))
            time.sleep(0.02)
        c.close()
    th = threading.Thread(target=publisher)
    t0 = time.perf_counter()
    th.start()
    time.sleep(3)
    t_kill = time.perf_counter()
    if how == "kill":
        print(f"[{t_kill - t0:5.2f}s] kill -9 r1（leader 所在节点）：进程消失，连接立刻断开")
        cl("kill", 1)
    else:
        print(f"[{t_kill - t0:5.2f}s] 暂停 r1（kill -STOP）：进程还在、连接不断，但不再响应，模拟机器卡死或网络静默中断")
        cl("pause", 1)
    for _ in range(240):
        time.sleep(0.25)
        line = leader(via=2)
        if line and "r1@vm" not in line.split("\t")[1]:
            print(f"[{time.perf_counter() - t0:5.2f}s] 新 leader：{line}")
            break
    time.sleep(5)
    stop.set()
    th.join()
    gaps = sorted(((b - a), i) for a, b, i, r in log)
    acks = sum(1 for x in log if x[3] == "ack")
    nacks = sum(1 for x in log if x[3] == "nack")
    print(f"发布 {len(log)} 条：ack {acks} 条，nack {nacks} 条；最长的一次确认等待 {gaps[-1][0]:.2f}s（第 {gaps[-1][1]} 条），"
          f"其余中位数 {gaps[len(gaps) // 2][0] * 1000:.1f} ms")
    worst = max(log, key=lambda x: x[1] - x[0])
    print(f"  最长那次等待：发布于 kill 后 {worst[0] - t_kill:+.2f}s，确认于 kill 后 {worst[1] - t_kill:+.2f}s")
    time.sleep(5)                                         # 队列消息数是统计值，有几秒延迟
    print("5 秒后队列里的消息数（经 r2 查询）：", cl("ctl", 2, "-q", "list_queues", "name", "messages").split(Q + "\t")[-1].split()[0])
    print("恢复 r1 ……", cl("resume", 1) if how == "pause" else cl("start", 1))
    time.sleep(3)
    print("r1 回来后：", leader(via=2))
    print(qstatus(via=2))


def minority():
    declare(1)
    print("开始前：", leader())
    cl("kill", 2)
    cl("kill", 3)
    print("kill -9 r2、r3，只剩 r1（3 个成员里的 1 个，不足多数）")
    result = {}
    c = pika.SelectConnection(pika.ConnectionParameters("localhost", PORTS[1]),
                              on_open_callback=lambda cn: cn.channel(on_open_callback=on_ch))
    t0 = time.perf_counter()

    def on_ch(ch):
        def on_confirm(f):
            result["at"] = time.perf_counter() - t0
            result["kind"] = type(f.method).__name__
            c.ioloop.call_later(0.5, c.ioloop.stop)
        ch.confirm_delivery(on_confirm, callback=lambda _f: ch.basic_publish("", Q, reading(1), PERSIST))

    def restart_r2():
        time.sleep(15)
        print(f"[{time.perf_counter() - t0:5.2f}s] 重启 r2：", cl("start", 2))
    threading.Thread(target=restart_r2, daemon=True).start()
    c.ioloop.call_later(60, c.ioloop.stop)
    c.ioloop.start()
    print(f"发布的那 1 条：{result.get('kind', '60 秒内没有结果')}，在发布后 {result.get('at', 0):.2f}s 收到")
    print("现在：", leader())
    cl("start", 3)


def memory():
    n = 100000
    for qtype in ("classic", "quorum"):
        name = f"t7.mem.{qtype}"
        declare(1, name, qtype)
        c = conn(1)
        ch = c.channel()
        ch.confirm_delivery()
        for i in range(n):
            ch.basic_publish("", name, reading(i, 200), PERSIST)
        c.close()
    time.sleep(3)
    print(cl("ctl", 1, "-q", "list_queues", "name", "type", "messages", "memory"))


def files():
    base = "/tmp/rmqc/n1/mnesia/r1@vm/quorum/r1@vm"
    print("r1 节点上的 quorum 目录（所有 quorum 队列共用的部分）：")
    for f in sorted(os.listdir(base)):
        p = os.path.join(base, f)
        if os.path.isfile(p):
            print(f"  {f:<34} {os.path.getsize(p):>12,} B")
    print("每个 quorum 队列成员自己的目录：")
    for d in sorted(os.listdir(base)):
        p = os.path.join(base, d)
        if not os.path.isdir(p):
            continue
        cfg = open(os.path.join(p, "config"), "rb").read() if os.path.exists(os.path.join(p, "config")) else b""
        name = next((q for q in ("meter.readings.qq", "t7.mem.quorum", "t7.lat.quorum") if q.encode() in cfg), "?")
        segs = [f for f in os.listdir(p) if f.endswith(".segment")]
        size = sum(os.path.getsize(os.path.join(p, f)) for f in segs)
        print(f"  {d:<22} 队列 {name:<18} 段文件 {len(segs)} 个，共 {size:>12,} B")


def poison():
    """同一条消息被 reject(requeue=True) 反复退回：quorum 队列计数并在第 20 次后丢弃；classic 队列不计数。"""
    for qtype in ("quorum", "classic"):
        name = f"t7.poison.{qtype}"
        declare(1, name, qtype)
        c = conn(1)
        ch = c.channel()
        ch.basic_publish("", name, reading(1), PERSIST)
        deliveries, seen = 0, []
        while deliveries < 25:
            m, props, body = ch.basic_get(name)
            if m is None:
                break
            deliveries += 1
            seen.append((deliveries, m.redelivered, (props.headers or {}).get("x-delivery-count")))
            ch.basic_reject(m.delivery_tag, requeue=True)
        time.sleep(0.5)
        left = ch.queue_declare(name, passive=True).method.message_count
        print(f"{qtype}：一共投递 {deliveries} 次，最后队列里还剩 {left} 条")
        for d, r, x in seen[:2] + seen[-2:]:
            print(f"   第 {d:2d} 次投递：redelivered={r}，x-delivery-count={x}")
        c.close()


if __name__ == "__main__":
    if sys.argv[1] == "failover":
        failover(sys.argv[2] if len(sys.argv) > 2 else "kill")
    else:
        {"status": status, "latency": latency, "minority": minority, "memory": memory, "files": files, "poison": poison}[sys.argv[1]]()
