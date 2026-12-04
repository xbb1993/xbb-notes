"""专题 6 实验：重复与乱序读数对增量的影响、幂等 receiver、确认时机、outbox（RabbitMQ 4.4.1 + pika 1.5 + SQLite）。
名称与数据均为虚构。用法：python3 t06.py dup|ackorder|outbox
本地复现：先 docker 起 broker（见笔记），再设环境变量 RMQCTL="docker exec rmq rabbitmqctl"。"""
import json, os, shlex, sqlite3, subprocess, sys, tempfile, time, warnings
warnings.filterwarnings("ignore", category=DeprecationWarning)   # pika 1.5 提示 BlockingConnection 将在 2.0 移除，不影响实验
import pika

CTL = shlex.split(os.environ.get("RMQCTL", "/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl"))
PARAMS = pika.ConnectionParameters("localhost")
Q = "meter.readings"
DIR = tempfile.mkdtemp(prefix="t06-")
R = {1: ("00:15", 1000.5), 2: ("00:30", 1001.2), 3: ("00:45", 1002.0), 4: ("01:00", 1002.9)}   # 正确增量：+0.7 +0.8 +0.9


def ctl(*args):
    return subprocess.run([*CTL, "-q", *args], capture_output=True, text=True).stdout.rstrip()


def qcount(name=Q):
    for line in ctl("list_queues", "name", "messages").splitlines():
        if line.split("\t")[0] == name:
            return int(line.split("\t")[1])


def msg(i):
    ts, kwh = R[i]
    return json.dumps({"meter": "m1", "ts": ts, "energy_kwh": kwh}), f"m1@{ts}"   # message_id = 电表 + 时间戳


def fresh(ch, name=Q):
    ch.queue_delete(name)
    ch.queue_declare(name, durable=True)


def publish(ch, i, name=Q):
    body, mid = msg(i)
    ch.basic_publish("", name, body, pika.BasicProperties(delivery_mode=2, message_id=mid))


# ---------- 两种 receiver ----------
def naive_db(path):
    db = sqlite3.connect(path)
    db.execute("CREATE TABLE IF NOT EXISTS readings(meter, ts, kwh)")
    db.execute("CREATE TABLE IF NOT EXISTS intervals(meter, ts, delta)")
    return db


def naive_handle(db, d):
    """朴素做法：拿\"上一条处理过的读数\"算增量，直接插入。"""
    last = db.execute("SELECT kwh FROM readings WHERE meter=? ORDER BY rowid DESC LIMIT 1", (d["meter"],)).fetchone()
    with db:
        db.execute("INSERT INTO readings VALUES(?,?,?)", (d["meter"], d["ts"], d["energy_kwh"]))
        if last:
            db.execute("INSERT INTO intervals VALUES(?,?,?)", (d["meter"], d["ts"], round(d["energy_kwh"] - last[0], 1)))
    return "写入"


def idem_db(path):
    db = sqlite3.connect(path)
    db.execute("CREATE TABLE IF NOT EXISTS readings(meter, ts, kwh, PRIMARY KEY(meter, ts))")
    db.execute("CREATE TABLE IF NOT EXISTS intervals(meter, ts, delta, PRIMARY KEY(meter, ts))")
    return db


def idem_handle(db, d):
    """幂等做法：(电表, 时间戳) 做唯一键；增量按时间戳找\"严格更早的那条\"，并重算后一段。"""
    m, ts, kwh = d["meter"], d["ts"], d["energy_kwh"]
    with db:                                                     # 读数与增量在同一个数据库事务里
        cur = db.execute("INSERT OR IGNORE INTO readings VALUES(?,?,?)", (m, ts, kwh))
        if cur.rowcount == 0:
            return "重复，跳过"
        prev = db.execute("SELECT kwh FROM readings WHERE meter=? AND ts<? ORDER BY ts DESC LIMIT 1", (m, ts)).fetchone()
        if prev:
            db.execute("INSERT OR REPLACE INTO intervals VALUES(?,?,?)", (m, ts, round(kwh - prev[0], 1)))
        nxt = db.execute("SELECT ts, kwh FROM readings WHERE meter=? AND ts>? ORDER BY ts LIMIT 1", (m, ts)).fetchone()
        if nxt:                                                  # 迟到的读数：后一段的增量要重算
            db.execute("INSERT OR REPLACE INTO intervals VALUES(?,?,?)", (m, nxt[0], round(nxt[1] - kwh, 1)))
            return f"写入，并重算 {nxt[0]} 那段"
    return "写入"


def consume_all(ch, name, db, handle, label):
    print(f"--- {label}")
    while True:
        m, p, body = ch.basic_get(name)
        if m is None:
            break
        d = json.loads(body)
        what = handle(db, d)                                     # 先写库（提交事务）……
        ch.basic_ack(m.delivery_tag)                             # ……再确认
        print(f"  收到 {d['ts']} {d['energy_kwh']}：{what}")
    rows = db.execute("SELECT ts, delta FROM intervals ORDER BY ts, rowid").fetchall()
    n = db.execute("SELECT count(*) FROM readings").fetchone()[0]
    print(f"  结果：readings 表 {n} 行；各区间增量 {rows}")


def dup():
    order = [1, 3, 2, 2, 4]          # 2 号读数比 3 号晚到（重投/竞争消费），而且到了两次（生产者重发）
    conn = pika.BlockingConnection(PARAMS)
    ch = conn.channel()
    ch.confirm_delivery()
    for name in ("q.naive", "q.idem"):
        fresh(ch, name)
        for i in order:
            publish(ch, i, name)
    print("到达顺序：", [R[i][0] for i in order], " 正确增量：00:30 +0.7，00:45 +0.8，01:00 +0.9")
    consume_all(ch, "q.naive", naive_db(f"{DIR}/naive.db"), naive_handle, "朴素 receiver")
    consume_all(ch, "q.idem", idem_db(f"{DIR}/idem.db"), idem_handle, "幂等 receiver")
    conn.close()


def ackorder():
    for mode in ("先确认后写库", "先写库后确认"):
        path = f"{DIR}/ack-{len(mode)}-{mode[1]}.db"
        idem_db(path).close()
        conn = pika.BlockingConnection(PARAMS)
        ch = conn.channel()
        fresh(ch)
        publish(ch, 2)
        conn.close()
        if os.fork() == 0:                                       # 子进程 = receiver，处理到一半崩溃
            c = pika.BlockingConnection(PARAMS)
            cch = c.channel()
            m, p, body = cch.basic_get(Q)
            db = idem_db(path)
            if mode == "先确认后写库":
                cch.basic_ack(m.delivery_tag)
                c.process_data_events(0.2)
                os._exit(1)                                      # 已确认，还没写库
            idem_handle(db, json.loads(body))                    # 已写库（事务已提交），还没确认
            os._exit(1)
        os.wait()
        time.sleep(0.5)
        db = idem_db(path)
        n = db.execute("SELECT count(*) FROM readings").fetchone()[0]
        print(f"{mode}：receiver 在两步之间崩溃 → 数据库 {n} 行，队列 {qcount()} 条")
        c = pika.BlockingConnection(PARAMS)
        cch = c.channel()
        m, p, body = cch.basic_get(Q)
        if m:
            what = idem_handle(db, json.loads(body))
            cch.basic_ack(m.delivery_tag)
            n = db.execute("SELECT count(*) FROM readings").fetchone()[0]
            print(f"  重启后收到 redelivered={m.redelivered} 的同一条：{what}；数据库 {n} 行")
        else:
            print("  重启后队列里什么也没有：这条读数永远丢了")
        c.close()


def gw_db(path):
    db = sqlite3.connect(path)
    db.execute("CREATE TABLE IF NOT EXISTS gw_readings(meter, ts, kwh, PRIMARY KEY(meter, ts))")
    db.execute("CREATE TABLE IF NOT EXISTS outbox(id INTEGER PRIMARY KEY, message_id, body, status)")
    return db


def outbox():
    conn = pika.BlockingConnection(PARAMS)
    ch = conn.channel()
    fresh(ch)
    conn.close()
    print("① 朴素做法：网关先提交自己的数据库事务，再发消息；两步之间崩溃")
    path = f"{DIR}/gw-naive.db"
    if os.fork() == 0:
        db = gw_db(path)
        body, mid = msg(2)
        with db:
            db.execute("INSERT INTO gw_readings VALUES('m1', ?, ?)", R[2])
        os._exit(1)                                              # 还没来得及发布
    os.wait()
    n = gw_db(path).execute("SELECT count(*) FROM gw_readings").fetchone()[0]
    print(f"  网关数据库 {n} 行，队列 {qcount()} 条 → 下游永远收不到这条读数")

    print("② outbox：读数和\"待发消息\"在同一个事务里写入，由中继负责发送")
    path = f"{DIR}/gw-outbox.db"
    db = gw_db(path)
    body, mid = msg(2)
    with db:                                                     # 同一个本地事务
        db.execute("INSERT INTO gw_readings VALUES('m1', ?, ?)", R[2])
        db.execute("INSERT INTO outbox(message_id, body, status) VALUES(?, ?, 'pending')", (mid, body))
    db.close()

    def relay(crash_after_publish):
        d = gw_db(path)
        c = pika.BlockingConnection(PARAMS)
        cch = c.channel()
        cch.confirm_delivery()
        for oid, mid_, body_ in d.execute("SELECT id, message_id, body FROM outbox WHERE status='pending'").fetchall():
            cch.basic_publish("", Q, body_, pika.BasicProperties(delivery_mode=2, message_id=mid_))   # 等到 ack 才返回
            if crash_after_publish:
                os._exit(1)                                      # 已收到 ack，还没把 outbox 标成已发送
            with d:
                d.execute("UPDATE outbox SET status='sent' WHERE id=?", (oid,))
        c.close()
        return d

    if os.fork() == 0:
        relay(crash_after_publish=True)
    os.wait()
    st = gw_db(path).execute("SELECT status FROM outbox").fetchall()
    print(f"  中继发布成功、标记前崩溃：outbox 状态 {st}，队列 {qcount()} 条")
    d = relay(crash_after_publish=False)
    st = d.execute("SELECT status FROM outbox").fetchall()
    print(f"  中继重启后再扫一遍：outbox 状态 {st}，队列 {qcount()} 条（同一条读数两份）")
    rdb = idem_db(f"{DIR}/recv.db")
    c = pika.BlockingConnection(PARAMS)
    consume_all(c.channel(), Q, rdb, idem_handle, "下游幂等 receiver")
    c.close()


if __name__ == "__main__":
    {"dup": dup, "ackorder": ackorder, "outbox": outbox}[sys.argv[1]]()
