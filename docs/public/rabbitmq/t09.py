"""专题 9 实验：毒消息与立即重回、投递计数（reject / nack）、死信头 x-death、两种死信策略、TTL + DLX 退避重试、4.3 的队列内延迟重试。
RabbitMQ 4.4.1 + pika 1.5，单节点。名称与数据均为虚构。会删除并重建以 t9. 开头的测试队列和交换机。
用法：python3 t09.py loop|count|xdeath|strategy|retry|delayed
本地复现：先 docker 起 broker（见笔记"本地复现"），再设环境变量 RMQCTL="docker exec rmq rabbitmqctl"。"""
import json, os, shlex, subprocess, sys, time, warnings
warnings.filterwarnings("ignore", category=DeprecationWarning)   # pika 1.5 提示 BlockingConnection 将在 2.0 移除，不影响实验
import pika

CTL = shlex.split(os.environ.get("RMQCTL", "/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl"))
PERSIST = pika.BasicProperties(delivery_mode=2, content_type="application/json")


def ctl(*args):
    return subprocess.run([*CTL, "-q", *args], capture_output=True, text=True).stdout.rstrip()


def conn():
    return pika.BlockingConnection(pika.ConnectionParameters("localhost"))


def chan(c):
    ch = c.channel()
    ch.confirm_delivery()      # 发布都等 confirm：保证消息已经进了队列，再去取（quorum 队列尤其需要）
    return ch


def pump(c, seconds):
    """让 pika 在这段时间里持续收发：process_data_events 一次只处理一批事件，要循环调用。"""
    end = time.perf_counter() + seconds
    while time.perf_counter() < end:
        c.process_data_events(time_limit=0.05)


def body(meter, seq, kwh):
    return json.dumps({"meter": meter, "seq": seq, "energy_kwh": kwh})


def qinfo(name, *cols):
    for line in ctl("list_queues", "name", *cols).splitlines():
        f = line.split("\t")
        if f[0] == name:
            return f[1:]


def fresh_queue(ch, name, **args):
    ch.queue_delete(name)
    ch.queue_declare(name, durable=True, arguments=args or None)


def short_death(h):
    """把 x-death 里的一项压成一行：队列、原因、次数、交换机、routing key。"""
    return {k: (v.decode() if isinstance(v, bytes) else v) for k, v in h.items() if k in ("queue", "reason", "count", "exchange", "routing-keys", "original-expiration")}


# ---------- 1. 毒消息 + 立即重回队列 ----------
def loop():
    """队列里依次是：毒消息 p（永远处理失败）、正常读数 m2、m3。一个消费者，prefetch 1，失败就 reject(requeue=True)。"""
    c = conn()
    ch = chan(c)
    for qtype in ("classic", "quorum"):
        name = f"t9.loop.{qtype}"
        fresh_queue(ch, name, **{"x-queue-type": qtype})
        ch.basic_publish("", name, "POISON", PERSIST)
        for i in (2, 3):
            ch.basic_publish("", name, body("m1", i, 1000.0 + i), PERSIST)
        seen = []
        t0 = time.perf_counter()

        def cb(chan, m, props, b):
            seen.append((round(time.perf_counter() - t0, 3), b))
            if b == b"POISON":
                chan.basic_reject(m.delivery_tag, requeue=True)
            else:
                chan.basic_ack(m.delivery_tag)
        ch.basic_qos(prefetch_count=1)
        tag = ch.basic_consume(name, cb)
        pump(c, 3)
        ch.basic_cancel(tag)
        poison = [t for t, b in seen if b == b"POISON"]
        normal = [(t, json.loads(b)["seq"], f"第 {k + 1} 次投递") for k, (t, b) in enumerate(seen) if b != b"POISON"]
        print(f"{qtype}：3 秒内毒消息被投递 {len(poison)} 次；正常读数在何时被处理：{normal or '一条也没有'}；队列剩余 {qinfo(name, 'messages')[0]} 条")
    c.close()


# ---------- 2. 哪种退回会计数 ----------
def count():
    """同一条消息取出后退回 25 次，分别用 reject、nack（单条）、nack（multiple=True），看 quorum 队列的计数与上限。"""
    c = conn()
    ch = chan(c)
    for how in ("reject", "nack", "nack_multiple"):
        name = "t9.count"
        fresh_queue(ch, name, **{"x-queue-type": "quorum"})
        ch.basic_publish("", name, body("m1", 1, 1000.1), PERSIST)
        n, last = 0, None
        while n < 25:
            m, props, b = ch.basic_get(name)
            if m is None:
                break
            n += 1
            h = props.headers or {}
            last = (h.get("x-delivery-count"), h.get("x-acquired-count"))
            if how == "reject":
                ch.basic_reject(m.delivery_tag, requeue=True)
            else:
                ch.basic_nack(m.delivery_tag, multiple=(how == "nack_multiple"), requeue=True)
        m, _, _ = ch.basic_get(name, auto_ack=True)                  # 再取一次：消息还在不在
        print(f"{how:14s}：投递 {n} 次；最后一次投递的 x-delivery-count={last[0]}、x-acquired-count={last[1]}；之后队列里{'还有这条消息' if m else '已经没有这条消息'}")
    c.close()


# ---------- 3. 四种死信原因与 x-death ----------
def xdeath():
    c = conn()
    ch = chan(c)
    ch.exchange_delete("t9.dlx")
    ch.exchange_declare("t9.dlx", "fanout", durable=True)
    fresh_queue(ch, "t9.dlq")
    ch.queue_bind("t9.dlq", "t9.dlx")
    dl = {"x-dead-letter-exchange": "t9.dlx"}
    # ① 被拒绝且不重回
    fresh_queue(ch, "t9.src.rejected", **dl)
    ch.basic_publish("", "t9.src.rejected", body("m1", 1, 1000.1), PERSIST)
    m, _, _ = ch.basic_get("t9.src.rejected")
    ch.basic_reject(m.delivery_tag, requeue=False)
    # ② 单条消息 TTL 过期
    fresh_queue(ch, "t9.src.expired", **dl)
    ch.basic_publish("", "t9.src.expired", body("m1", 2, 1000.2), pika.BasicProperties(delivery_mode=2, expiration="100"))
    # ③ 超过队列长度（默认溢出策略 drop-head：挤掉队头）
    fresh_queue(ch, "t9.src.maxlen", **dl, **{"x-max-length": 1})
    ch.basic_publish("", "t9.src.maxlen", body("m1", 3, 1000.3), PERSIST)
    ch.basic_publish("", "t9.src.maxlen", body("m1", 4, 1000.4), PERSIST)
    # ④ quorum 队列超过投递上限（这里设为 2）
    fresh_queue(ch, "t9.src.limit", **dl, **{"x-queue-type": "quorum", "x-delivery-limit": 2})
    ch.basic_publish("", "t9.src.limit", body("m1", 5, 1000.5), PERSIST)
    for _ in range(5):
        m, _, _ = ch.basic_get("t9.src.limit")
        if m is None:
            break
        ch.basic_reject(m.delivery_tag, requeue=True)
    time.sleep(1)
    while True:
        m, props, b = ch.basic_get("t9.dlq", auto_ack=True)
        if m is None:
            break
        h = props.headers or {}
        print(f"seq {json.loads(b)['seq']}：到达时 exchange={m.exchange!r} routing_key={m.routing_key!r}；"
              f"x-first-death-reason={h.get('x-first-death-reason')}，expiration={props.expiration}")
        for d in h.get("x-death", []):
            print("    x-death：", short_death(d))
    c.close()


# ---------- 4. 两种死信策略：死信交换机路由不到时 ----------
def strategy():
    c = conn()
    ch = chan(c)
    ch.exchange_delete("t9.dlx2")
    ch.exchange_declare("t9.dlx2", "direct", durable=True)      # 先不绑定任何队列：死信路由不到
    ch.queue_delete("t9.dlq2")
    for strat in ("at-most-once", "at-least-once"):
        src = f"t9.dl.{strat}"
        fresh_queue(ch, src, **{"x-queue-type": "quorum", "x-dead-letter-exchange": "t9.dlx2",
                                "x-dead-letter-strategy": strat, "x-overflow": "reject-publish"})
        ch.basic_publish("", src, body("m1", 1, 1000.1), PERSIST)
        m, _, _ = ch.basic_get(src)
        ch.basic_reject(m.delivery_tag, requeue=False)
        c.sleep(6)                                                # 队列统计约每 5 秒刷新一次
        print(f"{strat}：拒绝后 6 秒，源队列 messages / ready / unacked = {qinfo(src, 'messages', 'messages_ready', 'messages_unacknowledged')}")
        ch.queue_declare("t9.dlq2", durable=True)
        ch.queue_bind("t9.dlq2", "t9.dlx2", routing_key=src)    # 死信沿用原 routing key（源队列名）
        t0 = time.perf_counter()
        got = None
        limit = 30 if strat == "at-most-once" else 200             # at-least-once 的死信进程默认每 180 秒重试一次
        while time.perf_counter() - t0 < limit:
            if int(qinfo("t9.dlq2", "messages")[0]) > 0:
                got = time.perf_counter() - t0
                break
            c.sleep(0.5)                                             # 用 c.sleep 而不是 time.sleep：等待期间照常收发心跳
        print(f"   补上绑定后：目标队列{'在 %.1f 秒后收到这条死信' % got if got is not None else ' %d 秒内什么也没收到' % limit}；源队列 messages = {qinfo(src, 'messages')[0]}")
        ch.queue_delete("t9.dlq2")
    c.close()


# ---------- 5. TTL + 死信交换机做退避重试，最终进停车场 ----------
def retry():
    """主队列失败 → 拒绝（不重回）→ 死信到等待队列（TTL 2 秒）→ 过期后死信回主交换机 → 再试；第 4 次仍失败就转停车场。
    模拟：数据库在开始后 5 秒内不可用；m2 是格式错误的读数，永远处理不了。"""
    c = conn()
    ch = chan(c)
    for ex in ("t9.main", "t9.retry"):
        ch.exchange_delete(ex)
        ch.exchange_declare(ex, "direct", durable=True)
    fresh_queue(ch, "t9.work", **{"x-dead-letter-exchange": "t9.retry"})
    ch.queue_bind("t9.work", "t9.main", "reading")
    fresh_queue(ch, "t9.wait.2s", **{"x-message-ttl": 2000, "x-dead-letter-exchange": "t9.main"})
    ch.queue_bind("t9.wait.2s", "t9.retry", "reading")
    fresh_queue(ch, "t9.parked")
    MAX = 4
    t0 = time.perf_counter()
    ch.basic_publish("t9.main", "reading", body("m1", 1, 1000.1), PERSIST)
    ch.basic_publish("t9.main", "reading", '{"meter": "m1", "seq": 2, "energy_kwh": "坏数据"}', PERSIST)

    def cb(chan, m, props, b):
        now = time.perf_counter() - t0
        deaths = (props.headers or {}).get("x-death", [])
        attempt = 1 + sum(d["count"] for d in deaths if d["queue"] == "t9.work" and d["reason"] == "rejected")
        seq = json.loads(b)["seq"]
        try:
            if not isinstance(json.loads(b)["energy_kwh"], (int, float)):
                raise ValueError("读数格式错误")
            if now < 5:
                raise ConnectionError("数据库不可用")
            print(f"[{now:5.2f}s] seq {seq} 第 {attempt} 次尝试：写库成功 → ack")
            chan.basic_ack(m.delivery_tag)
        except Exception as e:
            if attempt >= MAX:
                hdr = dict(props.headers or {}, **{"x-error": str(e), "x-attempts": attempt})   # 保留原来的 x-death 历史
                chan.basic_publish("", "t9.parked", b, pika.BasicProperties(delivery_mode=2, headers=hdr))
                chan.basic_ack(m.delivery_tag)
                print(f"[{now:5.2f}s] seq {seq} 第 {attempt} 次尝试：{e} → 已达 {MAX} 次，转入停车场并 ack")
            else:
                chan.basic_reject(m.delivery_tag, requeue=False)
                print(f"[{now:5.2f}s] seq {seq} 第 {attempt} 次尝试：{e} → reject（不重回），进等待队列 2 秒")
    ch.basic_qos(prefetch_count=10)
    ch.basic_consume("t9.work", cb)
    pump(c, 10)
    m, props, b = ch.basic_get("t9.parked", auto_ack=True)
    if m:
        print("停车场里：", b.decode(), "| 头：", {k: (v.decode() if isinstance(v, bytes) else v) for k, v in props.headers.items() if k.startswith("x-e") or k == "x-attempts"})
        for d in props.headers.get("x-death", []):
            print("    x-death：", short_death(d))
    c.close()


# ---------- 6. 4.3 起 quorum 队列的延迟重试 ----------
def delayed():
    """x-delayed-retry-type=failed、最小 1000 ms、最大 3000 ms。毒消息每次 reject(requeue=True)，看它隔多久回来；其他读数是否被耽误。"""
    c = conn()
    ch = chan(c)
    name = "t9.dretry"
    fresh_queue(ch, name, **{"x-queue-type": "quorum", "x-delayed-retry-type": "failed",
                             "x-delayed-retry-min": 1000, "x-delayed-retry-max": 3000})
    ch.basic_publish("", name, "POISON", PERSIST)
    for i in (2, 3):
        ch.basic_publish("", name, body("m1", i, 1000.0 + i), PERSIST)
    t0 = time.perf_counter()
    last = [None]

    def cb(chan, m, props, b):
        now = time.perf_counter() - t0
        h = props.headers or {}
        if b == b"POISON":
            gap = "" if last[0] is None else f"，距上次退回 {now - last[0]:.2f} s"
            print(f"[{now:5.2f}s] 毒消息：x-delivery-count={h.get('x-delivery-count')}{gap} → reject(requeue=True)")
            last[0] = now
            chan.basic_reject(m.delivery_tag, requeue=True)
        else:
            print(f"[{now:5.2f}s] 正常读数 seq {json.loads(b)['seq']} → ack")
            chan.basic_ack(m.delivery_tag)
    ch.basic_qos(prefetch_count=1)
    ch.basic_consume(name, cb)
    pump(c, 13)
    c.close()


if __name__ == "__main__":
    modes = {"loop": loop, "count": count, "xdeath": xdeath, "strategy": strategy, "retry": retry, "delayed": delayed}
    if len(sys.argv) < 2 or sys.argv[1] not in modes:
        sys.exit(__doc__)
    modes[sys.argv[1]]()
