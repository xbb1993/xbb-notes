"""专题 4 实验：connection 与 channel、publisher confirm、事务、重发带来的重复（RabbitMQ 4.4.1 + pika 1.5）。
名称与数据均为虚构。用法：python3 t04.py channels|tags|bench|latency|nack|lost
本地复现：先 docker 起 broker（见笔记），再设环境变量 RMQCTL="docker exec rmq rabbitmqctl"。"""
import json, os, shlex, subprocess, sys, time, warnings
warnings.filterwarnings("ignore", category=DeprecationWarning)   # pika 1.5 提示 BlockingConnection 将在 2.0 移除，不影响实验
import pika
from pika.exceptions import ChannelClosedByBroker

CTL = shlex.split(os.environ.get("RMQCTL", "/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl"))
PARAMS = pika.ConnectionParameters("localhost")
Q = "meter.readings"


def ctl(*args):
    return subprocess.run([*CTL, "-q", *args], capture_output=True, text=True).stdout.rstrip()


def qcount(name=Q):
    for line in ctl("list_queues", "name", "messages").splitlines():
        if line.split("\t")[0] == name:
            return f"{name} 有 {line.split(chr(9))[1]} 条"
    return f"{name} 不存在"


def reading(i, size=0):
    d = {"meter": "m1", "seq": i, "energy_kwh": round(1000 + i * 0.7, 1)}
    if size:
        d["pad"] = "x" * max(0, size - 60)
    return json.dumps(d)


def reset_queue(ch, name=Q, args=None):
    ch.queue_delete(name)
    ch.queue_declare(name, durable=True, arguments=args)


def channels():
    conn = pika.BlockingConnection(PARAMS)
    a, b = conn.channel(), conn.channel()
    reset_queue(a)
    print("一条连接上开了两个 channel，编号：", a.channel_number, b.channel_number)
    print("协商出的 channel 上限 channel_max =", conn._impl.params.channel_max)
    print(ctl("list_channels", "connection", "number", "confirm"))
    print("\n在 channel", a.channel_number, "上用不同参数重复声明队列（durable=False）→")
    try:
        a.queue_declare(Q, durable=False)
    except ChannelClosedByBroker as e:
        print("  channel", a.channel_number, "被 broker 关闭：", e.reply_code, e.reply_text[:60])
    print("channel", a.channel_number, "is_open =", a.is_open, "| channel", b.channel_number, "is_open =", b.is_open,
          "| 连接 is_open =", conn.is_open)
    b.basic_publish("", Q, reading(1))
    print("channel", b.channel_number, "照样能发布；队列消息数：", qcount())
    conn.close()


class AsyncPublisher:
    """用 pika 的异步连接发布，直接观察 broker 发回的每一个 ack 帧。
    mode：none 不开 confirm | sync 在途最多 1 条（等同逐条同步）| batch 每批等一次 | async 异步回调
          tx 事务，每 batch 条 commit 一次 | rate 按固定速率发布（rate 条/秒），用来测稳定负载下的确认延迟"""

    def __init__(self, n, mode, batch=100, size=1000, window=0, rate=0):
        self.n, self.mode, self.batch, self.size, self.rate = n, mode, batch, size, rate
        self.window = 1 if mode == "sync" else window
        self.sent = 0
        self.unconfirmed = set()
        self.frames = []                       # (delivery_tag, multiple, 是 ack 吗)
        self.sent_at = {}
        self.latency = []
        self.conn = pika.SelectConnection(PARAMS, on_open_callback=self.on_open)

    def run(self):
        self.t0 = time.perf_counter()
        self.conn.ioloop.start()
        return self.t_end - self.t0

    def finish(self):
        self.t_end = time.perf_counter()
        self.conn.close()
        self.conn.ioloop.stop()

    def on_open(self, conn):
        conn.channel(on_open_callback=self.on_channel)

    def on_channel(self, ch):
        self.ch = ch
        if self.mode == "none":
            self.conn.ioloop.add_callback_threadsafe(self.publish_all_no_confirm)
        elif self.mode == "tx":
            ch.tx_select(lambda _f: self.tx_round())
        elif self.mode == "rate":
            ch.confirm_delivery(self.on_confirm, callback=lambda _f: self.tick())
        else:
            ch.confirm_delivery(self.on_confirm, callback=lambda _f: self.publish_more())

    def publish_one(self, track=True):
        self.sent += 1
        tag = self.sent                         # 这个 channel 上第几条，就是 broker 回 ack 时用的 delivery tag
        if track:
            self.unconfirmed.add(tag)
            self.sent_at[tag] = time.perf_counter()
        self.ch.basic_publish("", Q, reading(tag, self.size), pika.BasicProperties(delivery_mode=2))

    def publish_all_no_confirm(self):
        while self.sent < self.n:
            self.publish_one(track=False)
        self.finish()                           # 只代表全部写进了 socket，broker 收没收到不知道

    def tx_round(self):
        if self.sent >= self.n:
            return self.finish()
        for _ in range(min(self.batch, self.n - self.sent)):
            self.publish_one(track=False)
        self.ch.tx_commit(lambda _f: self.tx_round())   # 收到 tx.commit-ok 才发下一轮

    def tick(self):                             # 每 10 毫秒发 rate/100 条
        for _ in range(min(max(1, self.rate // 100), self.n - self.sent)):
            self.publish_one()
        if self.sent < self.n:
            self.conn.ioloop.call_later(0.01, self.tick)

    def publish_more(self):
        if self.mode == "batch":                # 发一批，等这一批全部确认后再发下一批
            for _ in range(min(self.batch, self.n - self.sent)):
                self.publish_one()
        else:                                   # sync / async：一直发，只受在途数量限制
            while self.sent < self.n and (not self.window or len(self.unconfirmed) < self.window):
                self.publish_one()

    def on_confirm(self, frame):
        m = frame.method
        self.frames.append((m.delivery_tag, m.multiple, isinstance(m, pika.spec.Basic.Ack)))
        done = [t for t in self.unconfirmed if t <= m.delivery_tag] if m.multiple else [m.delivery_tag]
        now = time.perf_counter()
        for t in done:
            self.unconfirmed.discard(t)
            self.latency.append(now - self.sent_at.pop(t))
        if self.sent >= self.n and not self.unconfirmed:
            self.finish()
        elif self.mode in ("async", "sync") or (self.mode == "batch" and not self.unconfirmed):
            self.publish_more()


def tags():
    conn = pika.BlockingConnection(PARAMS)
    reset_queue(conn.channel())
    conn.close()
    p = AsyncPublisher(1000, "async", size=200)
    p.run()
    multi = [f for f in p.frames if f[1]]
    print("发布 1000 条持久消息，broker 一共回了", len(p.frames), "个 ack 帧，其中 multiple=True 的", len(multi), "个")
    print("前 8 个 ack 帧 (delivery_tag, multiple, 是ack吗)：", p.frames[:8])
    print("最后一个 ack 帧：", p.frames[-1])
    conn = pika.BlockingConnection(PARAMS)
    reset_queue(conn.channel())
    conn.close()
    p = AsyncPublisher(5, "async", size=200, window=1)   # 在途最多 1 条：收到上一条的 ack 才发下一条
    p.run()
    print("在途最多 1 条时，5 条消息的 ack 帧：", p.frames)


def pct(xs, p):
    xs = sorted(xs)
    return xs[min(len(xs) - 1, int(len(xs) * p))] * 1000


def fresh_queue():
    conn = pika.BlockingConnection(PARAMS)
    reset_queue(conn.channel())
    conn.close()


def bench():
    n = int(os.environ.get("N", "10000"))
    cases = [("不开 confirm（只写进 socket）", dict(mode="none")),
             ("事务：每条 commit 一次", dict(mode="tx", batch=1)),
             ("事务：每 100 条 commit 一次", dict(mode="tx", batch=100)),
             ("confirm：逐条等待", dict(mode="sync")),
             ("confirm：每 100 条等一次", dict(mode="batch", batch=100)),
             ("confirm：异步回调", dict(mode="async"))]
    for size in (1000, 8000):
        print(f"\n== 每条约 {size} 字节的持久消息，发 {n} 条到 durable classic 队列（各跑 3 次取中位数）")
        for name, kw in cases:
            runs = []
            for _ in range(3):
                fresh_queue()
                runs.append(AsyncPublisher(n, size=size, **kw).run())
            dt = sorted(runs)[1]
            print(f"  {name:<20} 中位用时 {dt:6.2f}s  吞吐 {n / dt:8.0f} 条/秒")


def latency():
    """按固定速率持续发布，看稳定负载下从发布到收到 ack 的时间；再看一口气发完（队列一直忙）时的情况。"""
    for size in (1000, 8000):
        for rate in (500, 2000):
            fresh_queue()
            p = AsyncPublisher(rate * 4, "rate", size=size, rate=rate)
            p.run()
            print(f"每条约 {size:>4} 字节，{rate:>4} 条/秒 持续 4 秒：确认延迟 p50={pct(p.latency, .5):6.1f}ms "
                  f"p99={pct(p.latency, .99):6.1f}ms，共 {len(p.frames)} 个 ack 帧")
    for size in (1000, 8000):
        fresh_queue()
        p = AsyncPublisher(10000, "async", size=size)
        dt = p.run()
        print(f"每条约 {size:>4} 字节，异步一口气发 10000 条（{dt:.2f}s 发完）：确认延迟 p50={pct(p.latency, .5):6.1f}ms "
              f"p99={pct(p.latency, .99):6.1f}ms，共 {len(p.frames)} 个 ack 帧")


def nack():
    conn = pika.BlockingConnection(PARAMS)
    ch = conn.channel()
    reset_queue(ch, args={"x-max-length": 2, "x-overflow": "reject-publish"})
    ch.confirm_delivery()
    for i in (1, 2, 3):
        try:
            ch.basic_publish("", Q, reading(i), pika.BasicProperties(delivery_mode=2))
            print(f"第 {i} 条：收到 ack")
        except pika.exceptions.NackError as e:
            print(f"第 {i} 条：收到 nack（队列已满，溢出策略为 reject-publish）")
    print("队列消息数：", qcount())
    conn.close()


def lost():
    """生产者把消息写进 socket 后、收到 ack 之前崩溃：消息其实已经进了队列，但生产者不知道。"""
    conn = pika.BlockingConnection(PARAMS)
    reset_queue(conn.channel())
    conn.close()
    pid = os.fork()
    if pid == 0:                                # 子进程 = 第一次运行的生产者
        c = pika.BlockingConnection(PARAMS)
        ch = c.channel()
        ch._impl.confirm_delivery(lambda f: None)   # 开 confirm，但不等 ack
        c.process_data_events(0.2)
        ch.basic_publish("", Q, reading(2), pika.BasicProperties(delivery_mode=2, message_id="m1-2"))
        c.process_data_events(0)                # 把数据推进 socket
        os._exit(1)                             # 还没读到 ack 就崩溃
    os.waitpid(pid, 0)
    time.sleep(0.5)
    print("生产者崩溃前没有收到 ack，按规则视为\"未确认\"。此时队列：", qcount())
    c = pika.BlockingConnection(PARAMS)
    ch = c.channel()
    ch.confirm_delivery()
    ch.basic_publish("", Q, reading(2), pika.BasicProperties(delivery_mode=2, message_id="m1-2"))
    print("重启后重发这条并收到 ack。此时队列：", qcount())
    for _ in range(2):
        m, props, body = ch.basic_get(Q, auto_ack=True)
        print("  取出：message_id =", props.message_id, "| body =", body.decode())
    c.close()


if __name__ == "__main__":
    {"channels": channels, "tags": tags, "bench": bench, "latency": latency, "nack": nack, "lost": lost}[sys.argv[1]]()
