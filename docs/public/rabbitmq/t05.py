"""专题 5 实验：自动/手动确认、重新投递、prefetch、竞争消费与顺序、consumer timeout、单活消费者、按电表分区
（RabbitMQ 4.4.1 + pika 1.5）。名称与数据均为虚构。
用法：python3 t05.py autoack|manual|fair|prefetch|requeue|compete|timeout|sac|hash
本地复现：先 docker 起 broker（见笔记），再设环境变量 RMQCTL="docker exec rmq rabbitmqctl"。"""
import json, os, shlex, subprocess, sys, threading, time, warnings
warnings.filterwarnings("ignore", category=DeprecationWarning)   # pika 1.5 提示 BlockingConnection 将在 2.0 移除，不影响实验
import pika

CTL = shlex.split(os.environ.get("RMQCTL", "/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl"))
PARAMS = pika.ConnectionParameters("localhost")
Q = "meter.readings"
PERSIST = pika.BasicProperties(delivery_mode=2)


def ctl(*args):
    return subprocess.run([*CTL, "-q", *args], capture_output=True, text=True).stdout.rstrip()


def qstate(name=Q):
    for line in ctl("list_queues", "name", "messages_ready", "messages_unacknowledged").splitlines():
        f = line.split("\t")
        if f[0] == name:
            return f"{name}: ready={f[1]} unacked={f[2]}"
    return f"{name} 不存在"


def reading(meter, seq):
    return json.dumps({"meter": meter, "seq": seq, "energy_kwh": round(1000 + seq * 0.7, 1)})


def setup(name=Q, n=0, meter="m1", args=None):
    conn = pika.BlockingConnection(PARAMS)
    ch = conn.channel()
    ch.queue_delete(name)
    ch.queue_declare(name, durable=True, arguments=args)
    for i in range(1, n + 1):
        ch.basic_publish("", name, reading(meter, i), PERSIST)
    conn.close()


def autoack():
    setup(n=10)
    print("发布 10 条后：", qstate())
    if os.fork() == 0:
        c = pika.BlockingConnection(PARAMS)
        ch = c.channel()
        for m, p, body in ch.consume(Q, auto_ack=True):       # 自动确认：broker 发出去就算确认
            print("  receiver 处理第", json.loads(body)["seq"], "条，处理到一半崩溃")
            time.sleep(0.5)
            os._exit(1)
    os.wait()
    time.sleep(0.5)
    print("receiver 崩溃后：", qstate(), " ← 10 条全没了，只有 1 条被处理过")


def manual():
    setup(n=10)
    if os.fork() == 0:
        c = pika.BlockingConnection(PARAMS)
        ch = c.channel()
        ch.basic_qos(prefetch_count=4)                          # 最多 4 条已投递未确认
        done = 0
        for m, p, body in ch.consume(Q):                       # 手动确认
            done += 1
            if done <= 3:
                ch.basic_ack(m.delivery_tag)
                print(f"  receiver 处理完第 {json.loads(body)['seq']} 条并确认（delivery tag = {m.delivery_tag}）")
            else:
                print(f"  receiver 收到第 {json.loads(body)['seq']} 条（delivery tag = {m.delivery_tag}），还没确认就卡住")
                time.sleep(1.5)
                os._exit(1)
    time.sleep(1)
    print("崩溃前：", qstate())
    os.wait()
    time.sleep(0.5)
    print("崩溃后：", qstate())
    c = pika.BlockingConnection(PARAMS)
    ch = c.channel()
    got = []
    while True:
        m, p, body = ch.basic_get(Q, auto_ack=True)
        if m is None:
            break
        got.append((json.loads(body)["seq"], m.redelivered))
    print("新的 receiver 取到 (seq, redelivered)：", got)
    c.close()


def consumer_thread(name, qname, work_s, prefetch, log, stop_after_idle=1.0, first_slow=None):
    c = pika.BlockingConnection(PARAMS)
    ch = c.channel()
    if prefetch is not None:
        ch.basic_qos(prefetch_count=prefetch)
    n = 0
    for m, p, body in ch.consume(qname, inactivity_timeout=stop_after_idle):
        if m is None:
            break
        n += 1
        d = json.loads(body)
        time.sleep(first_slow if (first_slow and n == 1) else work_s)
        log.append((time.perf_counter(), name, d["meter"], d["seq"]))
        ch.basic_ack(m.delivery_tag)
    ch.cancel()
    c.close()


def run_two(log, prefetch, slow_s, first_slow=None, publish_first=False, n=60):
    """两个消费者各用一条连接；publish_first=True 表示消息先进队列、消费者后到（例如消费端重启）。"""
    setup(n=n if publish_first else 0)
    ts = [threading.Thread(target=consumer_thread, args=("A", Q, 0.005, prefetch, log, 1.5)),
          threading.Thread(target=consumer_thread, args=("B", Q, slow_s, prefetch, log, 1.5, first_slow))]
    for t in ts:
        t.start()
        time.sleep(0.2)                                       # 让 A 先注册、B 后注册
    if not publish_first:
        c = pika.BlockingConnection(PARAMS)
        ch = c.channel()
        for i in range(1, n + 1):
            ch.basic_publish("", Q, reading("m1", i), PERSIST)
        c.close()
    t0 = time.perf_counter()
    [t.join() for t in ts]
    return t0


def fair():
    for publish_first in (False, True):
        for prefetch in (0, 1):
            log = []
            t0 = run_two(log, prefetch, 0.1, publish_first=publish_first)
            end = max(x[0] for x in log) - t0
            cnt = {k: sum(1 for x in log if x[1] == k) for k in ("A", "B")}
            when = "60 条先进队列、A 先连上" if publish_first else "A、B 都连上后再发 60 条"
            tail = "" if publish_first else f"，全部处理完用时 {end:.2f}s"
            print(f"{when}，prefetch={prefetch}（0 表示不限）：快的 A 处理 {cnt['A']} 条，慢的 B 处理 {cnt['B']} 条{tail}")


def prefetch():
    n = 20000
    for pf in (1, 10, 100, 250, 0):
        setup(n=n)
        c = pika.BlockingConnection(PARAMS)
        ch = c.channel()
        ch.basic_qos(prefetch_count=pf)
        t0 = time.perf_counter()
        k = 0
        for m, p, body in ch.consume(Q):
            ch.basic_ack(m.delivery_tag)
            k += 1
            if k == n:
                break
        dt = time.perf_counter() - t0
        ch.cancel()
        c.close()
        print(f"prefetch={pf:<4}（0 表示不限）：逐条确认消费 {n} 条，用时 {dt:5.2f}s，{n / dt:7.0f} 条/秒")


def requeue():
    for qtype in ("classic", "quorum"):
        for pf in (1, 10):
            setup(n=6, args={"x-queue-type": qtype})
            c = pika.BlockingConnection(PARAMS)
            ch = c.channel()
            ch.basic_qos(prefetch_count=pf)
            order, nacked = [], False
            for m, p, body in ch.consume(Q, inactivity_timeout=1):
                if m is None:
                    break
                seq = json.loads(body)["seq"]
                if seq == 2 and not nacked:                     # 第 2 条第一次处理失败：nack 并放回队列
                    nacked = True
                    ch.basic_nack(m.delivery_tag, requeue=True)
                    order.append("2✗")
                    continue
                order.append(f"{seq}{'(重投)' if m.redelivered else ''}")
                ch.basic_ack(m.delivery_tag)
            ch.cancel()
            c.close()
            print(f"{qtype:>7} 队列，prefetch={pf:<2}：处理顺序 {' → '.join(order)}")


def compete():
    log = []
    run_two(log, 1, 0.01, first_slow=0.3, n=6)                  # B 处理它的第一条时慢了 0.3 秒
    log.sort()
    t0 = log[0][0]
    print("两个 receiver（prefetch=1）竞争消费 m1 的 6 条读数，按处理完成的时间排序：")
    last = None
    for t, who, meter, seq in log:
        kwh = round(1000 + seq * 0.7, 1)
        delta = "" if last is None else f"，用\"上一条处理完的读数\"算增量 = {kwh - last:+.1f}"
        print(f"  {t - t0:5.2f}s  receiver {who} 处理完 seq={seq}（{kwh} kWh）{delta}")
        last = kwh
    print("  正确的增量应该每段都是 +0.7")


def timeout():
    print("① 给 classic 队列加每队列参数 x-consumer-timeout：")
    try:
        setup("t5.timeout.classic", n=1, args={"x-consumer-timeout": 5000, "x-queue-type": "classic"})
    except pika.exceptions.ChannelClosedByBroker as e:
        print("  声明失败：", e.reply_code, e.reply_text)
    print("② 把节点级 consumer_timeout 临时改成 5 秒；classic 队列不带参数，quorum 队列带 x-consumer-timeout=5000")
    print("  ", ctl("eval", "application:set_env(rabbit, consumer_timeout, 5000)."))
    setup("t5.timeout.classic", n=1, args={"x-queue-type": "classic"})
    setup("t5.timeout.quorum", n=1, args={"x-queue-type": "quorum", "x-consumer-timeout": 5000})
    c = pika.BlockingConnection(PARAMS)
    chs = {}
    t0 = time.perf_counter()
    for qtype in ("classic", "quorum"):
        ch = c.channel()
        name = f"t5.timeout.{qtype}"
        ch.basic_qos(prefetch_count=1)
        ch.add_on_cancel_callback(lambda f, n=name: print(f"  [{time.perf_counter() - t0:5.1f}s] 收到 broker 的 basic.cancel：{n} 上的消费者被取消"))
        ch.basic_consume(name, lambda *a: None)                 # 收到消息，但永远不确认
        chs[qtype] = ch
    for k in range(5):
        c.process_data_events(time_limit=15)
        cons = sorted(l.split("\t")[0] for l in ctl("list_consumers", "queue_name").splitlines()[1:])
        print(f"  [{time.perf_counter() - t0:5.1f}s] 还在的消费者：{cons} | {qstate('t5.timeout.classic')} | {qstate('t5.timeout.quorum')}")
    print("  各 channel 是否还开着：", {k: v.is_open for k, v in chs.items()})
    c.close()
    ctl("eval", "application:set_env(rabbit, consumer_timeout, 1800000).")


def sac():
    setup(n=0, args={"x-single-active-consumer": True})
    log, conns = [], []

    def run(name):
        c = pika.BlockingConnection(PARAMS)
        conns.append((name, c))
        ch = c.channel()
        ch.basic_qos(prefetch_count=10)
        ch.basic_consume(Q, lambda chh, m, p, b: (log.append((name, json.loads(b)["seq"])), chh.basic_ack(m.delivery_tag)),
                         consumer_tag=name)
        return c
    a, b = run("A"), run("B")
    print(ctl("list_consumers", "queue_name", "consumer_tag", "active"))
    pub = pika.BlockingConnection(PARAMS)
    pch = pub.channel()
    for i in range(1, 7):
        pch.basic_publish("", Q, reading("m1", i), PERSIST)
    for _ in range(10):
        a.process_data_events(0.1); b.process_data_events(0.1)
    print("发布 6 条后：", log)
    a.close()
    print("关闭 A 的连接后：")
    time.sleep(0.5)
    print(ctl("list_consumers", "queue_name", "consumer_tag", "active"))
    for i in range(7, 10):
        pch.basic_publish("", Q, reading("m1", i), PERSIST)
    for _ in range(10):
        b.process_data_events(0.1)
    print("再发布 3 条后：", log)
    b.close(); pub.close()


def hash_():
    conn = pika.BlockingConnection(PARAMS)
    ch = conn.channel()
    ch.exchange_delete("meter.hash")
    ch.exchange_declare("meter.hash", "x-modulus-hash", durable=True)   # 4.3 起内置，不用插件
    for i in range(2):
        q = f"meter.readings.p{i}"
        ch.queue_delete(q)
        ch.queue_declare(q, durable=True, arguments={"x-single-active-consumer": True})
        ch.queue_bind(q, "meter.hash", "")                                # 这种交换机忽略 binding key
    for rnd in range(1, 4):
        for meter in ("m1", "m2", "m3", "m4", "m5", "m6"):
            ch.basic_publish("meter.hash", meter, reading(meter, rnd), PERSIST)   # routing key = 电表编号
    where = {}
    for i in range(2):
        q = f"meter.readings.p{i}"
        while True:
            m, p, body = ch.basic_get(q, auto_ack=True)
            if m is None:
                break
            d = json.loads(body)
            where.setdefault(d["meter"], []).append((q[-2:], d["seq"]))
    for meter in sorted(where):
        print(f"  {meter}: {where[meter]}")
    conn.close()


if __name__ == "__main__":
    {"autoack": autoack, "manual": manual, "fair": fair, "prefetch": prefetch, "requeue": requeue,
     "compete": compete, "timeout": timeout, "sac": sac, "hash": hash_}[sys.argv[1]]()
