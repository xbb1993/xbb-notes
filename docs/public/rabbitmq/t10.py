"""专题 10 实验：TTL + 死信交换机做延迟队列的队头阻塞、按延迟档位分队列、4.4 quorum 队列原生延迟（AMQP 0-9-1 头 x-opt-delivery-time）、缺数检查。
RabbitMQ 4.4.1 + pika 1.5，单节点。名称与数据均为虚构。会删除并重建以 t10. 开头的测试队列。
用法：python3 t10.py hol|tiers|native|stats|gap
本地复现：先 docker 起 broker（见笔记"本地复现"），再设环境变量 RMQCTL="docker exec rmq rabbitmqctl"。"""
import json, os, shlex, subprocess, sys, time, warnings
warnings.filterwarnings("ignore", category=DeprecationWarning)   # pika 1.5 提示 BlockingConnection 将在 2.0 移除，不影响实验
import pika

CTL = shlex.split(os.environ.get("RMQCTL", "/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl"))


def ctl(*args):
    return subprocess.run([*CTL, "-q", *args], capture_output=True, text=True).stdout.rstrip()


def setup():
    c = pika.BlockingConnection(pika.ConnectionParameters("localhost"))
    ch = c.channel()
    ch.confirm_delivery()
    return c, ch


def fresh_queue(ch, name, **args):
    ch.queue_delete(name)
    ch.queue_declare(name, durable=True, arguments=args or None)


def now_ms():
    return int(time.time() * 1000)


def collect(c, ch, queue, seconds, t0):
    """在 queue 上消费 seconds 秒，打印每条消息到达的时刻。"""
    def cb(chan, m, props, b):
        d = json.loads(b)
        print(f"   [{time.perf_counter() - t0:5.2f}s] 收到 {d['name']}（希望延迟 {d['delay']} s）")
        chan.basic_ack(m.delivery_tag)
    tag = ch.basic_consume(queue, cb)
    end = time.perf_counter() + seconds
    while time.perf_counter() < end:
        c.process_data_events(time_limit=0.05)
    ch.basic_cancel(tag)


def msg(name, delay):
    return json.dumps({"name": name, "delay": delay})


# ---------- 1. 一个延迟队列、每条消息自带 TTL：队头阻塞 ----------
def hol():
    c, ch = setup()
    fresh_queue(ch, "t10.target")
    fresh_queue(ch, "t10.delay", **{"x-dead-letter-exchange": "", "x-dead-letter-routing-key": "t10.target"})
    t0 = time.perf_counter()
    ch.basic_publish("", "t10.delay", msg("A", 5), pika.BasicProperties(delivery_mode=2, expiration="5000"))
    ch.basic_publish("", "t10.delay", msg("B", 1), pika.BasicProperties(delivery_mode=2, expiration="1000"))
    print("先发 A（TTL 5 秒），再发 B（TTL 1 秒），都进同一个延迟队列 t10.delay：")
    c.sleep(2)
    print(f"   [{time.perf_counter() - t0:5.2f}s] 延迟队列里还有 {ch.queue_declare('t10.delay', passive=True).method.message_count} 条"
          f"（B 的 TTL 早就到了）")
    collect(c, ch, "t10.target", 5, t0)
    c.close()


# ---------- 2. 按延迟档位分队列：每个队列一个固定 TTL ----------
def tiers():
    c, ch = setup()
    fresh_queue(ch, "t10.target")
    for s in (1, 5):
        fresh_queue(ch, f"t10.delay.{s}s", **{"x-message-ttl": s * 1000, "x-dead-letter-exchange": "",
                                               "x-dead-letter-routing-key": "t10.target"})
    t0 = time.perf_counter()
    ch.basic_publish("", "t10.delay.5s", msg("A", 5), pika.BasicProperties(delivery_mode=2))
    ch.basic_publish("", "t10.delay.1s", msg("B", 1), pika.BasicProperties(delivery_mode=2))
    print("先发 A 到 5 秒档队列，再发 B 到 1 秒档队列：")
    collect(c, ch, "t10.target", 6, t0)
    c.close()


# ---------- 3. 4.4 quorum 队列原生延迟：用 AMQP 0-9-1 的消息头 ----------
def native():
    """同样三条消息分别发到 quorum 队列和 classic 队列，边消费边看到达时刻。"""
    c, ch = setup()
    for qtype in ("quorum", "classic"):
        q = f"t10.native.{qtype}"
        fresh_queue(ch, q, **{"x-queue-type": qtype})
        base = now_ms()
        t0 = time.perf_counter()
        for name, delay in (("A", 5), ("B", 1), ("C", 0)):
            hdr = {"x-opt-delivery-time": base + delay * 1000} if delay else None
            ch.basic_publish("", q, msg(name, delay), pika.BasicProperties(delivery_mode=2, headers=hdr))
        print(f"{qtype} 队列：依次发 A（头 x-opt-delivery-time = 现在 + 5 秒）、B（+1 秒）、C（不带这个头），三条都已 confirm")
        collect(c, ch, q, 6 if qtype == "quorum" else 1, t0)
    c.close()


# ---------- 5. 延迟中的消息算不算"在队列里" ----------
def stats():
    c, ch = setup()
    q = "t10.native.stats"
    fresh_queue(ch, q, **{"x-queue-type": "quorum"})
    ch.basic_publish("", q, msg("D", 20), pika.BasicProperties(delivery_mode=2, headers={"x-opt-delivery-time": now_ms() + 20000}))
    c.sleep(6)                                        # 队列统计约每 5 秒刷新一次
    line = [l for l in ctl("list_queues", "name", "messages", "messages_ready", "messages_unacknowledged").splitlines() if l.startswith(q)]
    print("发一条 20 秒后才到期的消息，6 秒后 list_queues（name messages ready unacked）：", line)
    m, _, _ = ch.basic_get(q)
    print("此时 basic.get：", "取到了" if m else "取不到（还没到期）")
    c.close()


# ---------- 4. 缺数检查：每条读数顺带预约一条"检查"消息 ----------
def gap():
    """电表 m1 每 1 秒报一条读数，报了 3 条后断线。每条读数入库时，预约一条 3 秒后到期的检查消息（真实场景是 30 分钟）。
    检查消息到期时：如果这块表在那之后有更新的读数，就忽略；没有，就报"缺数"。"""
    c, ch = setup()
    fresh_queue(ch, "t10.check", **{"x-queue-type": "quorum"})
    latest = {}                                       # receiver 自己的"每块表最新读数时间"（真实场景在数据库里）
    t0 = time.perf_counter()

    def schedule(meter, ts):
        ch.basic_publish("", "t10.check", json.dumps({"meter": meter, "ts": ts}),
                         pika.BasicProperties(delivery_mode=2, headers={"x-opt-delivery-time": now_ms() + 3000}))

    def on_check(chan, m, props, b):
        d = json.loads(b)
        t = time.perf_counter() - t0
        if latest[d["meter"]] > d["ts"]:
            print(f"   [{t:5.2f}s] 检查 {d['meter']}@{d['ts']:.0f}s：之后已有新读数（最新 {latest[d['meter']]:.0f}s）→ 忽略")
        else:
            print(f"   [{t:5.2f}s] 检查 {d['meter']}@{d['ts']:.0f}s：3 秒内没有新读数 → 报缺数")
        chan.basic_ack(m.delivery_tag)
    ch.basic_consume("t10.check", on_check)
    for i in range(3):                                # 0、1、2 秒各一条读数，之后断线
        ts = time.perf_counter() - t0
        latest["m1"] = ts
        schedule("m1", ts)
        print(f"   [{ts:5.2f}s] 收到读数 m1@{ts:.0f}s，入库，并预约 3 秒后的检查")
        end = time.perf_counter() + 1
        while time.perf_counter() < end:
            c.process_data_events(time_limit=0.05)
    end = time.perf_counter() + 4
    while time.perf_counter() < end:
        c.process_data_events(time_limit=0.05)
    c.close()


if __name__ == "__main__":
    modes = {"hol": hol, "tiers": tiers, "native": native, "stats": stats, "gap": gap}
    if len(sys.argv) < 2 or sys.argv[1] not in modes:
        sys.exit(__doc__)
    modes[sys.argv[1]]()
