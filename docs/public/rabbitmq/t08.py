"""专题 8 实验：集群里复制什么、classic 队列所在节点宕机、quorum 队列故障转移时的消费者、
元数据存储的多数派、心跳检测死连接、客户端重连、维护模式（RabbitMQ 4.4.1 三节点集群 + pika 1.5）。
名称与数据均为虚构。
用法：python3 t08.py meta|classic_down|classic_noconfirm|buffer|qq_consumer|khepri|heartbeat|reconnect|drain
集群：本目录 cluster.sh 在单机起 r1@vm / r2@vm / r3@vm，AMQP 端口 5681 / 5682 / 5683（主机名须为 vm）。
本地复现：与专题 7 相同，见笔记"本地复现"一节。"""
import json, os, subprocess, sys, threading, time, warnings
warnings.filterwarnings("ignore", category=DeprecationWarning)
import pika
from pika.exceptions import AMQPConnectionError, ChannelClosedByBroker, NackError, UnroutableError, StreamLostError

HERE = os.path.dirname(os.path.abspath(__file__))
CLUSTER = os.environ.get("CLUSTER", os.path.join(HERE, "cluster.sh"))
PORTS = {1: 5681, 2: 5682, 3: 5683}
PERSIST = pika.BasicProperties(delivery_mode=2)


def cl(*args):
    return subprocess.run([CLUSTER, *map(str, args)], capture_output=True, text=True).stdout.rstrip()


def conn(n, **kw):
    return pika.BlockingConnection(pika.ConnectionParameters("localhost", PORTS[n], **kw))


def reading(i):
    return json.dumps({"meter": "m1", "seq": i, "energy_kwh": round(1000 + i * 0.7, 1)})


def rows(n, *cols, name=None):
    out = cl("ctl", n, "-q", "list_queues", "name", *cols)
    return [l for l in out.splitlines() if name is None or l.startswith(name + "\t")]


def meta():
    c = conn(1)
    ch = c.channel()
    ch.exchange_declare("t8.meter", "direct", durable=True)
    ch.queue_declare("t8.cq", durable=True)                       # classic 队列：放在声明它的连接所在的节点（r1）
    ch.queue_bind("t8.cq", "t8.meter", "reading")
    c.close()
    print("在 r1 上声明交换机、classic 队列和绑定；到 r3 上查询：")
    print("  r3 的 list_exchanges：", [l for l in cl("ctl", 3, "-q", "list_exchanges", "name", "type").splitlines() if "t8." in l])
    print("  r3 的 list_bindings：", [l for l in cl("ctl", 3, "-q", "list_bindings", "source_name", "destination_name", "routing_key").splitlines() if "t8." in l])
    print("  r3 的 list_queues（name type 所在节点）：", rows(3, "type", "leader", name="t8.cq"))


def classic_down():
    c = conn(2)                                                   # 连 r2 声明：classic 队列放在 r2
    ch = c.channel()
    ch.queue_delete("t8.cq2")
    ch.queue_declare("t8.cq2", durable=True)
    ch.confirm_delivery()
    for i in range(1, 11):
        ch.basic_publish("", "t8.cq2", reading(i), PERSIST)
    c.close()
    print("宕机前（经 r1 查询）：", rows(1, "type", "leader", "messages", name="t8.cq2"))
    print(cl("kill", 2))
    time.sleep(3)
    print("宕机后（经 r1 查询）：", rows(1, "type", "leader", "messages", "state", name="t8.cq2"))
    c = conn(1)
    ch = c.channel()
    ch.confirm_delivery()
    for label, kw in (("不带 mandatory", {}), ("带 mandatory", {"mandatory": True})):
        try:
            ch.basic_publish("", "t8.cq2", reading(99), PERSIST, **kw)
            print(f"  经 r1 发布 1 条（{label}）：收到 ack")
        except UnroutableError:
            print(f"  经 r1 发布 1 条（{label}）：被退回（basic.return），随后收到 ack")
        except NackError:
            print(f"  经 r1 发布 1 条（{label}）：收到 nack")
    for what, op in (("被动声明队列", "passive"), ("basic.get", "get"), ("basic.consume", "consume")):
        t1 = time.perf_counter()
        r = subprocess.run([sys.executable, __file__, "_op", op, "90"], capture_output=True, text=True, timeout=None)
        print(f"  经 r1 {what}：{r.stdout.strip() or r.stderr.strip()[-160:]}（{time.perf_counter() - t1:.1f}s）")
    print(cl("start", 2))
    time.sleep(3)
    print("r2 恢复后：", rows(1, "type", "leader", "messages", "state", name="t8.cq2"))


def classic_noconfirm():
    """classic 队列所在节点宕机期间，不开 confirm 发布：生产者收不到任何信号。"""
    c = conn(2)
    ch = c.channel()
    ch.queue_delete("t8.cq3")
    ch.queue_declare("t8.cq3", durable=True)
    ch.confirm_delivery()                                         # 宕机前这 1 条等 confirm，确保已写进文件（专题 3）
    ch.basic_publish("", "t8.cq3", reading(1), PERSIST)
    c.close()
    print("宕机前：", rows(1, "type", "leader", "messages", name="t8.cq3"))
    print(cl("kill", 2))
    time.sleep(3)
    c = conn(1)
    ch = c.channel()                                              # 不开 confirm
    for i in range(2, 5):
        ch.basic_publish("", "t8.cq3", reading(i), PERSIST)
    c.process_data_events(time_limit=2)
    print("  经 r1 发布 3 条（不开 confirm）：basic_publish 没有报错；2 秒后 channel 是否开着：", ch.is_open)
    c.close()
    print(cl("start", 2))
    time.sleep(3)
    print("r2 恢复后：", rows(1, "type", "leader", "messages", "state", name="t8.cq3"), "（宕机期间发的 3 条不在）")


def buffer():
    """对照专题 3：不等 confirm 的持久消息，发布后马上 kill -9 节点，可能还在写缓冲里没写进文件。"""
    for wait in (0.3, 5):
        c = conn(2)
        ch = c.channel()
        ch.queue_delete("t8.cq4")
        ch.queue_declare("t8.cq4", durable=True)
        ch.basic_publish("", "t8.cq4", reading(1), PERSIST)       # 不开 confirm
        c.close()
        time.sleep(wait)
        print(cl("kill", 2), "/", cl("start", 2))
        time.sleep(2)
        print(f"  不等 confirm、发布后 {wait} s 才 kill：重启后", rows(1, "messages", name="t8.cq4"))


def qq_consumer():
    c = conn(2)
    ch = c.channel()
    ch.queue_delete("t8.qq")
    ch.queue_declare("t8.qq", durable=True, arguments={"x-queue-type": "quorum"})   # leader 放在 r2
    ch.confirm_delivery()
    for i in range(1, 11):
        ch.basic_publish("", "t8.qq", reading(i), PERSIST)
    c.close()
    print("开始：", rows(1, "leader", "members", name="t8.qq"))
    cc = conn(1)                                                  # 消费者连在 r1，不在 leader 上
    cch = cc.channel()
    cch.basic_qos(prefetch_count=5)
    got, cancelled = [], []
    cch.add_on_cancel_callback(lambda f: cancelled.append(time.perf_counter()))
    cch.basic_consume("t8.qq", lambda chh, m, p, b: got.append((m.delivery_tag, json.loads(b)["seq"], m.redelivered)))
    cc.process_data_events(1)
    print("消费者（连在 r1）手里未确认：", got)
    print(cl("kill", 2))
    t0 = time.perf_counter()
    while time.perf_counter() - t0 < 8:
        cc.process_data_events(0.5)
    print("leader 宕机 8 秒后：", rows(1, "leader", "members", "online", name="t8.qq"))
    print("  消费者是否被取消：", bool(cancelled), "| channel 是否开着：", cch.is_open)
    for tag, seq, red in list(got):
        cch.basic_ack(tag)
    cc.process_data_events(2)
    while True:
        cc.process_data_events(1)
        if len(got) >= 10:
            break
        if time.perf_counter() - t0 > 20:
            break
    print("  把手里的 5 条逐条 ack 之后，消费者陆续收到 (delivery tag, seq, redelivered)：", got[5:])
    for tag, seq, red in got[5:]:
        cch.basic_ack(tag)
    cc.process_data_events(2)
    time.sleep(5)
    print("  全部 ack 后：", rows(1, "messages", name="t8.qq"))
    cc.close()
    print(cl("start", 2))


def khepri():
    c = conn(1)
    c.channel().queue_delete("t8.new")
    c.close()
    print(cl("kill", 2), "/", cl("kill", 3))
    time.sleep(2)
    t0 = time.perf_counter()
    r = subprocess.run([CLUSTER, "ctl", "1", "-q", "list_queues", "name", "type", "--timeout", "15"], capture_output=True, text=True)
    print(f"只剩 r1：list_queues（读）用时 {time.perf_counter() - t0:.1f}s，返回码 {r.returncode}，输出前两行：{r.stdout.splitlines()[:2]}")
    c = conn(1)
    ch = c.channel()
    t0 = time.perf_counter()
    try:
        ch.queue_declare("t8.new", durable=True)
        print(f"只剩 r1：声明新队列成功（{time.perf_counter() - t0:.1f}s）")
    except ChannelClosedByBroker as e:
        print(f"只剩 r1：声明新队列失败（{time.perf_counter() - t0:.1f}s）：{e.reply_code} {e.reply_text[:120]}")
    except Exception as e:
        print(f"只剩 r1：声明新队列出错（{time.perf_counter() - t0:.1f}s）：{type(e).__name__} {e}")
    try:
        c.close()
    except Exception:
        pass
    print(cl("start", 2))
    time.sleep(2)
    print("r2 回来（3 个节点里有 2 个，元数据存储恢复多数）")
    print("  list_queues 里有没有 t8.new：", [l for l in cl("ctl", 1, "-q", "list_queues", "name", "state").splitlines() if "t8.new" in l])
    print("  只列 r1 本地的队列（--local）：", [l for l in cl("ctl", 1, "-q", "list_queues", "--local", "name").splitlines() if "t8.new" in l])
    t1 = time.perf_counter()
    r = subprocess.run([sys.executable, __file__, "_op", "declare_new", "90"], capture_output=True, text=True)
    print(f"  再次声明 t8.new：{r.stdout.strip()}（{time.perf_counter() - t1:.1f}s）")
    print("  rabbitmqctl delete_queue t8.new：", cl("ctl", 1, "-q", "delete_queue", "t8.new") or "完成")
    c = conn(1)
    t1 = time.perf_counter()
    c.channel().queue_declare("t8.new", durable=True)
    print(f"  删除后再声明：成功（{time.perf_counter() - t1:.2f}s）")
    c.close()
    print(cl("start", 3))


def heartbeat():
    for hb in (4, 0):
        c = conn(1, heartbeat=hb, blocked_connection_timeout=None)
        ch = c.channel()
        ch.queue_declare("t8.hb", durable=True)
        print(f"heartbeat = {hb}{'（0 = 关闭心跳）' if hb == 0 else ' 秒'}：暂停 r1（kill -STOP）后继续用这条连接")
        cl("pause", 1)
        t0 = time.perf_counter()
        result = "40 秒内没有发现连接已经没用了"
        done = threading.Event()

        def resume_later():
            done.wait(40)
            cl("resume", 1)
        threading.Thread(target=resume_later, daemon=True).start()
        try:
            while time.perf_counter() - t0 < 40:
                c.process_data_events(time_limit=1)
        except (StreamLostError, AMQPConnectionError) as e:
            result = f"{time.perf_counter() - t0:.1f}s 后客户端判定连接断开：{type(e).__name__}"
        done.set()
        print("  ", result)
        time.sleep(2)
        try:
            c.close()
        except Exception:
            pass
        time.sleep(3)


def reconnect():
    """最简单的客户端恢复：按节点列表轮流连接；断开后重连下一个节点，并重发没收到 ack 的消息。"""
    c = conn(1)
    ch = c.channel()
    ch.queue_delete("t8.rq")
    ch.queue_declare("t8.rq", durable=True, arguments={"x-queue-type": "quorum"})
    c.close()
    hosts, idx, i, unconfirmed, log = [1, 2, 3], 0, 0, None, []
    killed = False
    t0 = time.perf_counter()
    while i < 60:
        try:
            n = hosts[idx % 3]
            c = conn(n, heartbeat=5)
            ch = c.channel()
            ch.confirm_delivery()
            log.append(f"[{time.perf_counter() - t0:5.2f}s] 连上 r{n}")
            while i < 60:
                if unconfirmed is None:
                    i += 1
                    unconfirmed = i
                ch.basic_publish("", "t8.rq", reading(unconfirmed), PERSIST)
                unconfirmed = None
                if i == 20 and not killed:
                    killed = True
                    log.append(f"[{time.perf_counter() - t0:5.2f}s] 第 20 条已确认，kill -9 当前连接的 r{n}")
                    cl("kill", n)
                time.sleep(0.02)
            c.close()
        except (AMQPConnectionError, StreamLostError, ChannelClosedByBroker) as e:
            log.append(f"[{time.perf_counter() - t0:5.2f}s] 连接断开（{type(e).__name__}），第 {unconfirmed} 条没收到 ack，换下一个节点")
            idx += 1
            time.sleep(1)
    for l in log:
        print(l)
    time.sleep(3)
    print("队列：", rows(3, "messages", name="t8.rq"), "（发了 60 条）")
    print(cl("start", 1))


def drain():
    c = conn(1)
    ch = c.channel()
    for k in range(3):
        ch.queue_delete(f"t8.d{k}")
        ch.queue_declare(f"t8.d{k}", durable=True, arguments={"x-queue-type": "quorum"})   # leader 都在 r1
    c.close()
    print("drain 前：", [l.split("\t")[:2] for l in rows(2, "leader") if l.startswith("t8.d")])
    print("检查 r1 是否 quorum 关键：", cl("diag", 1, "-q", "check_if_node_is_quorum_critical") or "通过（停掉它不会让任何 quorum 队列失去多数）")
    out = cl("upgrade", 1, "drain")
    print("rabbitmq-upgrade drain r1：", out.splitlines()[-1:])
    time.sleep(3)
    print("drain 后：", [l.split("\t")[:2] for l in rows(2, "leader") if l.startswith("t8.d")])
    try:
        conn(1)
        print("drain 后连 r1：成功")
    except AMQPConnectionError as e:
        print("drain 后连 r1：失败（不再接受客户端连接）", type(e).__name__)
    out = cl("upgrade", 1, "revive")
    print("rabbitmq-upgrade revive r1：", out.splitlines()[-1:])
    time.sleep(2)
    print("revive 后（leader 不会自己搬回来）：", [l.split("\t")[:2] for l in rows(2, "leader") if l.startswith("t8.d")])
    cl("queues", 1, "rebalance", "quorum", "--queue-pattern", "^t8\\.d")
    time.sleep(2)
    print("rabbitmq-queues rebalance quorum 之后：", [l.split("\t")[:2] for l in rows(2, "leader") if l.startswith("t8.d")])


def _op(op, limit=15):
    """在子进程里做一次操作，最多等 15 秒（broker 可能一直不回应）。"""
    def watchdog():
        time.sleep(limit)
        print(f"{limit} 秒内没有任何回应")
        os._exit(0)
    threading.Thread(target=watchdog, daemon=True).start()
    try:
        ch = conn(1).channel()
        if op == "passive":
            ch.queue_declare("t8.cq2", passive=True)
            print("成功")
        elif op == "declare_new":
            ch.queue_declare("t8.new", durable=True)
            print("成功")
        elif op == "get":
            m = ch.basic_get("t8.cq2")
            print("成功，取到", "空" if m[0] is None else "1 条")
        else:
            ch.basic_consume("t8.cq2", lambda *a: None)
            print("成功注册消费者")
    except ChannelClosedByBroker as e:
        print(f"channel 被关闭 {e.reply_code} {e.reply_text[:100]}")
    os._exit(0)


if __name__ == "__main__" and sys.argv[1] == "_op":
    _op(sys.argv[2], int(sys.argv[3]) if len(sys.argv) > 3 else 15)
elif __name__ == "__main__":
    {"meta": meta, "classic_down": classic_down, "classic_noconfirm": classic_noconfirm, "buffer": buffer, "qq_consumer": qq_consumer, "khepri": khepri,
     "heartbeat": heartbeat, "reconnect": reconnect, "drain": drain}[sys.argv[1]]()
