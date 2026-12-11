#!/usr/bin/env python3
"""专题 12：电表数据接入链路的综合演练（3 节点集群，AMQP 端口 5681～5683）

先用专题 7 的 cluster.sh 组好集群（cluster.sh form），再运行：
  python3 t12.py baseline     # 演练 0：基线，1000 条读数，校验数据库
  python3 t12.py killrecv     # 演练 1：kill -9 正在消费的 receiver
  python3 t12.py killleader [pin|both|both5s]  # 演练 2：kill -9 队列 leader 所在节点（见函数说明）
  python3 t12.py memalarm     # 演练 3：把一个节点的内存水位调到极低，触发内存告警
  python3 t12.py poison [秒]  # 演练 4：毒消息 + 数据库暂时不可用（默认 6 秒；试试 20）
  python3 t12.py backfill [async|sync]  # 演练 5：补传 10 万条（网关用异步 / 同步 confirm，默认 async）
环境变量：CLUSTER = cluster.sh 的路径（默认 ./cluster.sh），T12_DIR = 数据库和日志目录（默认 /tmp/t12）。
内部用的子命令：receiver 名字 [首选分区]、gateway 起始表号 表数 每表条数 [每秒条数]。
本脚本会删除并重建 meter.in、meter.dlx、meter.readings.p0/p1、meter.parking。
"""
import json, os, random, signal, sqlite3, subprocess, sys, time, warnings
warnings.filterwarnings('ignore')
import pika
from pika.exceptions import (AMQPConnectionError, AMQPChannelError, NackError, UnroutableError,
                             StreamLostError, ConnectionClosedByBroker, ChannelClosedByBroker)

HERE = os.path.dirname(os.path.abspath(__file__))
CLUSTER = os.environ.get('CLUSTER', os.path.join(HERE, 'cluster.sh'))
D = os.environ.get('T12_DIR', '/tmp/t12')
DB = os.path.join(D, 'meter.db')
DBDOWN = os.path.join(D, 'dbdown')           # 这个文件存在 = 数据库"暂时不可用"
PORTS = [5681, 5682, 5683]
PARTS = ['meter.readings.p0', 'meter.readings.p1']
BASE_TS = 1796083200                          # 2026-12-01T00:00:00Z
T0 = time.time()


def now():
    return time.time() - T0


def log(*a):
    print(f'[{now():6.1f}s]', *a, flush=True)


def params(order=None, name='t12'):
    ports = order or PORTS
    return [pika.ConnectionParameters('localhost', p, heartbeat=5, blocked_connection_timeout=None,
                                      connection_attempts=1, socket_timeout=3,
                                      client_properties={'connection_name': name}) for p in ports]


def ctl(n, *args, timeout=60):
    r = subprocess.run([CLUSTER, 'ctl', str(n), '-q', *args], capture_output=True, text=True, timeout=timeout)
    return r.stdout


def any_ctl(*args, timeout=60):
    """在第一个能响应的节点上执行 rabbitmqctl"""
    for n in (1, 2, 3):
        try:
            out = subprocess.run([CLUSTER, 'ctl', str(n), '-q', *args], capture_output=True, text=True,
                                 timeout=timeout)
            if out.returncode == 0:
                return out.stdout
        except subprocess.TimeoutExpired:
            pass
    return ''


def reading(m, i):
    return {'meter': f'm{m}', 'ts': BASE_TS + i * 900, 'energy_kwh': round(1000 + m * 10 + i * 0.5, 1), 'seq': i}


# ---------------- 拓扑 ----------------
QARGS = {
    'x-queue-type': 'quorum',
    'x-single-active-consumer': True,          # 每个分区同一时刻只有一个 receiver 在消费 → 按电表保序
    'x-delivery-limit': 5,                     # 最后一道防线：投递超过 5 次进停车场
    'x-delayed-retry-type': 'failed',          # 4.3+：退回的消息延迟再投（1 s、2 s、3 s、4 s…）
    'x-delayed-retry-min': 1000,
    'x-delayed-retry-max': 4000,
    'x-dead-letter-exchange': 'meter.dlx',
    'x-dead-letter-strategy': 'at-least-once',
    'x-overflow': 'reject-publish',            # at-least-once 死信的前提；队列满时生产者收到 nack
    'x-max-length': 200000,
}


def topology():
    c = pika.BlockingConnection(params([5681]))
    ch = c.channel()
    for q in PARTS + ['meter.parking']:
        ch.queue_delete(q)
    for x in ('meter.in', 'meter.dlx'):
        ch.exchange_delete(x)
    ch.exchange_declare('meter.in', 'x-modulus-hash', durable=True)   # 按 routing key（电表号）的哈希选分区
    ch.exchange_declare('meter.dlx', 'fanout', durable=True)
    ch.queue_declare('meter.parking', durable=True, arguments={'x-queue-type': 'quorum'})
    ch.queue_bind('meter.parking', 'meter.dlx')
    for q in PARTS:
        ch.queue_declare(q, durable=True, arguments=QARGS)
        ch.queue_bind(q, 'meter.in', '')
    c.close()


def reset_db():
    os.makedirs(D, exist_ok=True)
    for f in (DB, DB + '-wal', DB + '-shm', DBDOWN):
        if os.path.exists(f):
            os.remove(f)
    for f in os.listdir(D):
        if f.endswith('.json') or f.endswith('.log'):
            os.remove(os.path.join(D, f))
    db = sqlite3.connect(DB)
    db.execute('PRAGMA journal_mode=WAL')
    db.execute('CREATE TABLE readings(meter TEXT NOT NULL, ts INTEGER NOT NULL, energy REAL NOT NULL, delta REAL,'
               ' PRIMARY KEY(meter, ts))')
    db.commit()
    db.close()


# ---------------- receiver：幂等写库 ----------------
def store(db, r):
    """幂等：同一 (meter, ts) 只写一次；乱序到达时按时间找前一条算增量，并重算后一条（专题 6）"""
    m, ts, e = r['meter'], r['ts'], r['energy_kwh']
    cur = db.cursor()
    cur.execute('BEGIN IMMEDIATE')
    try:
        if cur.execute('SELECT 1 FROM readings WHERE meter=? AND ts=?', (m, ts)).fetchone():
            db.rollback()
            return 'dup'
        prev = cur.execute('SELECT energy FROM readings WHERE meter=? AND ts<? ORDER BY ts DESC LIMIT 1',
                           (m, ts)).fetchone()
        cur.execute('INSERT INTO readings VALUES(?,?,?,?)', (m, ts, e, None if prev is None else round(e - prev[0], 3)))
        nxt = cur.execute('SELECT ts, energy FROM readings WHERE meter=? AND ts>? ORDER BY ts ASC LIMIT 1',
                          (m, ts)).fetchone()
        if nxt:
            cur.execute('UPDATE readings SET delta=? WHERE meter=? AND ts=?', (round(nxt[1] - e, 3), m, nxt[0]))
        db.commit()
        return 'new'
    except Exception:
        db.rollback()
        raise


def receiver(name, first=None, slow=0, pin=0):
    st = {'name': name, 'pid': os.getpid(), 'new': 0, 'dup': 0, 'redelivered': 0, 'transient': 0, 'poison': 0,
          'reconnects': 0, 'node': None, 'queues': {}, 'max_dc': 0}
    out = os.path.join(D, f'recv-{name}.json')
    db = sqlite3.connect(DB, timeout=30, isolation_level=None)
    db.execute('PRAGMA synchronous=NORMAL')
    last_dump = [0.0]

    def dump(force=False):
        if force or time.time() - last_dump[0] > 0.5:
            json.dump(st, open(out + '.tmp', 'w'))
            os.replace(out + '.tmp', out)
            last_dump[0] = time.time()

    def on_msg(ch, m, props, body):
        qn = consumer_q.get(m.consumer_tag, '?')
        st['queues'][qn] = st['queues'].get(qn, 0) + 1
        if m.redelivered:
            st['redelivered'] += 1
        dc = (props.headers or {}).get('x-delivery-count', 0) or 0
        st['max_dc'] = max(st['max_dc'], dc)
        try:
            r = json.loads(body)
            assert isinstance(r, dict) and 'meter' in r
        except Exception:
            st['poison'] += 1                       # 永久性失败：格式错误，重试没用 → 直接进停车场
            ch.basic_reject(m.delivery_tag, requeue=False)
            dump()
            return
        if os.path.exists(DBDOWN):
            st['transient'] += 1                    # 暂时性失败：退回，由队列延迟再投
            ch.basic_reject(m.delivery_tag, requeue=True)
            dump()
            return
        if slow:
            time.sleep(slow / 1000)                 # 模拟较慢的写库
        try:
            res = store(db, r)
        except Exception:
            st['transient'] += 1                    # 没分清的异常一律当暂时性 → 靠 delivery-limit 兜底
            ch.basic_reject(m.delivery_tag, requeue=True)
            dump()
            return
        st[res] += 1
        ch.basic_ack(m.delivery_tag)               # 先写库、后确认
        dump(force=bool(slow))

    consumer_q = {}
    order = PORTS[:]
    random.shuffle(order)
    if pin:
        order = [pin] + [p for p in order if p != pin]   # 优先连指定节点
    stop = [False]
    signal.signal(signal.SIGTERM, lambda *a: stop.__setitem__(0, True))
    while not stop[0]:
        try:
            c = pika.BlockingConnection(params(order, f'receiver-{name}'))
            st['node'] = c._impl.params.port
            ch = c.channel()
            ch.basic_qos(prefetch_count=50)
            qs = PARTS[:] if not first else [first] + [q for q in PARTS if q != first]
            for i, q in enumerate(qs):
                if i and first:
                    c.sleep(2)                      # 先注册首选分区，过 2 s 再注册另一个（让两个 receiver 各当一个分区的活跃消费者）
                consumer_q[ch.basic_consume(q, on_msg, consumer_tag=f'{name}-{q[-2:]}')] = q
            dump(True)
            while not stop[0]:
                c.process_data_events(time_limit=0.5)
                dump()
            c.close()
        except (AMQPConnectionError, AMQPChannelError, StreamLostError, ConnectionClosedByBroker,
                ChannelClosedByBroker) as e:
            st['reconnects'] += 1
            dump(True)
            time.sleep(1)
    dump(True)


# ---------------- 网关：confirm + mandatory + 断线重发 ----------------
def gateway(m0, nm, per, rate=0, name='gw', pin=0):
    st = {'name': name, 'ok': 0, 'nack': 0, 'returned': 0, 'reconnects': 0, 'republished': 0, 'blocked': [],
          'max_confirm_ms': 0, 'slow': [], 'node': None, 'done': False, 't_start': time.time(), 'gaps': []}
    fail_at = [None]
    out = os.path.join(D, f'gw-{name}.json')

    def dump():
        json.dump(st, open(out + '.tmp', 'w'))
        os.replace(out + '.tmp', out)

    msgs = [(m, i) for i in range(per) for m in range(m0, m0 + nm)]   # 按时间顺序，各表交替
    k = 0
    c = ch = None
    order = PORTS[:]
    random.shuffle(order)
    if pin:
        order = [pin] + [p for p in order if p != pin]   # 优先连指定节点
    t_last = time.time()
    while k < len(msgs):
        if ch is None:
            try:
                c = pika.BlockingConnection(params(order, f'gateway-{name}'))
                st['node'] = c._impl.params.port
                c.add_on_connection_blocked_callback(lambda *a: st['blocked'].append(['blocked', time.time()]))
                c.add_on_connection_unblocked_callback(lambda *a: st['blocked'].append(['unblocked', time.time()]))
                ch = c.channel()
                ch.confirm_delivery()
            except Exception:
                st['reconnects'] += 1
                c = ch = None
                time.sleep(1)
                continue
        m, i = msgs[k]
        r = reading(m, i)
        t1 = time.time()
        try:
            ch.basic_publish('meter.in', r['meter'], json.dumps(r).encode(),
                             pika.BasicProperties(delivery_mode=2, message_id=f"{r['meter']}-{i}",
                                                  content_type='application/json'), mandatory=True)
            ms = (time.time() - t1) * 1000
            st['max_confirm_ms'] = max(st['max_confirm_ms'], round(ms))
            if ms > 1000:
                st['slow'].append([round(t1, 2), round(ms)])
            st['ok'] += 1
            k += 1
            c.process_data_events(0)                # pika 阻塞式连接只在这里执行 blocked / unblocked 回调（专题 11）
            if fail_at[0]:
                st['gaps'].append(round(time.time() - fail_at[0], 2))   # 从发现断线到重新拿到 confirm
                fail_at[0] = None
        except UnroutableError:
            st['returned'] += 1                     # 没有队列可去：等一下再发同一条
            time.sleep(0.5)
        except NackError:
            st['nack'] += 1                         # broker 拒收（队列满或内部错误）：退避后重发同一条
            time.sleep(0.5)
        except Exception:
            st['reconnects'] += 1                   # 连接断了：这条没拿到 confirm，换节点重连后重发
            st['republished'] += 1
            fail_at[0] = fail_at[0] or time.time()
            try:
                c.close()
            except Exception:
                pass
            c = ch = None
            time.sleep(0.5)
        if rate:
            t_last += 1.0 / rate
            d = t_last - time.time()
            if d > 0:
                time.sleep(d)
            else:
                t_last = time.time()
        dump()
    st['done'] = True
    st['t_end'] = time.time()
    dump()
    try:
        c.close()
    except Exception:
        pass


def agateway(m0, nm, per, name='agw', window=500):
    """异步 confirm：最多 window 条在途，收到 ack（可能是批量 multiple）就补发；nack 的重新排队。
    只用于补传演练，没写断线重连（演练 5 不杀节点）。"""
    st = {'name': name, 'ok': 0, 'nack': 0, 'returned': 0, 'reconnects': 0, 'republished': 0, 'blocked': [],
          'max_confirm_ms': 0, 'node': None, 'done': False, 't_start': time.time(), 'acks_frames': 0}
    out = os.path.join(D, f'gw-{name}.json')
    msgs = [(m, i) for i in range(per) for m in range(m0, m0 + nm)]
    todo = list(range(len(msgs)))[::-1]          # 栈：待发的下标
    outstanding = {}                              # delivery tag → (下标, 发出时刻)
    seq = [0]
    order = PORTS[:]
    random.shuffle(order)

    def dump():
        json.dump(st, open(out + '.tmp', 'w'))
        os.replace(out + '.tmp', out)

    def publish_more(ch):
        while todo and len(outstanding) < window:
            k = todo.pop()
            m, i = msgs[k]
            r = reading(m, i)
            ch.basic_publish('meter.in', r['meter'], json.dumps(r).encode(),
                             pika.BasicProperties(delivery_mode=2, message_id=f"{r['meter']}-{i}"), mandatory=True)
            seq[0] += 1
            outstanding[seq[0]] = (k, time.time())

    def on_confirm(frame, ch, conn):
        mth = frame.method
        tags = [t for t in outstanding if t <= mth.delivery_tag] if mth.multiple else [mth.delivery_tag]
        st['acks_frames'] += 1
        for t in tags:
            k, t1 = outstanding.pop(t)
            st['max_confirm_ms'] = max(st['max_confirm_ms'], round((time.time() - t1) * 1000))
            if isinstance(mth, pika.spec.Basic.Ack):
                st['ok'] += 1
            else:
                st['nack'] += 1
                todo.append(k)
        if time.time() - st.setdefault('_d', 0) > 0.3:
            st['_d'] = time.time()
            dump()
        if not todo and not outstanding:
            st['done'] = True
            st['t_end'] = time.time()
            dump()
            conn.close()
        else:
            publish_more(ch)

    def on_channel(ch, conn):
        ch.add_on_return_callback(lambda *a: st.__setitem__('returned', st['returned'] + 1))
        ch.confirm_delivery(lambda f: on_confirm(f, ch, conn))
        publish_more(ch)

    def on_open(conn):
        st['node'] = conn.params.port
        conn.add_on_connection_blocked_callback(lambda *a: st['blocked'].append(['blocked', time.time()]))
        conn.add_on_connection_unblocked_callback(lambda *a: st['blocked'].append(['unblocked', time.time()]))
        conn.channel(on_open_callback=lambda ch: on_channel(ch, conn))

    p = params(order, f'gateway-{name}')[0]
    conn = pika.SelectConnection(p, on_open_callback=on_open,
                                 on_close_callback=lambda c, e: c.ioloop.stop())
    conn.ioloop.start()
    dump()


# ---------------- 校验与观察 ----------------
def verify(meters, per, extra=''):
    db = sqlite3.connect(DB, timeout=30)
    rows = db.execute('SELECT meter, ts, energy, delta FROM readings ORDER BY meter, ts').fetchall()
    by = {}
    for m, ts, e, d in rows:
        by.setdefault(m, []).append((ts, e, d))
    missing = wrong = 0
    for mm in meters:
        lst = by.get(f'm{mm}', [])
        exp = [reading(mm, i) for i in range(per)]
        have = {ts for ts, _, _ in lst}
        missing += sum(1 for r in exp if r['ts'] not in have)
        for j, (ts, e, d) in enumerate(lst):
            want = None if j == 0 else round(e - lst[j - 1][1], 3)
            if d != want:
                wrong += 1
    log(f'校验数据库：{len(rows)} 行（应为 {len(meters) * per}），缺 {missing} 条，增量算错 {wrong} 行{extra}')
    return missing, wrong


def qstat():
    out = any_ctl('list_queues', 'name', 'messages', 'messages_ready', 'messages_unacknowledged', 'consumers',
                  '--no-table-headers', timeout=30)
    res = {}
    for line in out.splitlines():
        p = line.split()
        if len(p) == 5 and p[0].startswith('meter.'):
            res[p[0]] = tuple(int(x) for x in p[1:])
    return res


def db_rows():
    try:
        return sqlite3.connect(DB, timeout=30).execute('SELECT count(*) FROM readings').fetchone()[0]
    except Exception:
        return -1


def wait_rows(n, limit=600, every=5, show=True):
    t = time.time()
    while time.time() - t < limit:
        r = db_rows()
        if show:
            log(f'  数据库 {r} 行')
        if r >= n:
            return True
        time.sleep(every)
    return False


def rstat(name):
    try:
        return json.load(open(os.path.join(D, f'recv-{name}.json')))
    except Exception:
        return {}


def gstat(name):
    try:
        return json.load(open(os.path.join(D, f'gw-{name}.json')))
    except Exception:
        return {}


def spawn(*args):
    return subprocess.Popen([sys.executable, os.path.abspath(__file__), *args],
                            stdout=open(os.path.join(D, f'{"-".join(args)}.log'), 'w'), stderr=subprocess.STDOUT)


def stop(*procs):
    for p in procs:
        if p.poll() is None:
            p.send_signal(signal.SIGTERM)
    for p in procs:
        try:
            p.wait(10)
        except subprocess.TimeoutExpired:
            p.kill()


def rsum(name):
    s = rstat(name)
    return (f"receiver {name}：新写 {s.get('new')}、重复 {s.get('dup')}、redelivered {s.get('redelivered')}、"
            f"暂时性退回 {s.get('transient')}、毒消息 {s.get('poison')}、重连 {s.get('reconnects')}、"
            f"按分区 {s.get('queues')}、连在端口 {s.get('node')}")


def gsum(name):
    s = gstat(name)
    return (f"网关 {name}：confirm 成功 {s.get('ok')}、nack {s.get('nack')}、退回 {s.get('returned')}、"
            f"重连 {s.get('reconnects')}、重发 {s.get('republished')}、最长一次等 confirm {s.get('max_confirm_ms')} ms、"
            f"连在端口 {s.get('node')}" + (f"、ack 帧 {s.get('acks_frames')} 个" if s.get('acks_frames') else '') + (f"、断线到恢复 {s.get('gaps')} s" if s.get('gaps') else ''))


def active_consumers():
    out = any_ctl('list_consumers', 'queue_name', 'consumer_tag', 'active', '--no-table-headers', timeout=30)
    rows = sorted(l.split() for l in out.splitlines() if l.startswith('meter.'))
    return '；'.join(f"{q[-2:]}: {t.split('-')[0]}{'（活跃）' if a == 'true' else '（待命）'}" for q, t, a in rows)


def leaders():
    out = any_ctl('list_queues', 'name', 'leader', '--no-table-headers', timeout=30)
    return {p[0]: p[1] for p in (l.split() for l in out.splitlines()) if len(p) == 2 and p[0].startswith('meter.')}


def prepare(title):
    log(f'==== {title}')
    reset_db()
    topology()


# ---------------- 演练 ----------------
def baseline():
    prepare('演练 0：基线（20 块表 × 50 条 = 1000 条；2 个 receiver，各首选一个分区）')
    a = spawn('receiver', 'A', PARTS[0])
    b = spawn('receiver', 'B', PARTS[1])
    time.sleep(4)
    log('活跃消费者：', active_consumers())
    gateway(1, 20, 50, name='base')
    log(gsum('base'))
    wait_rows(1000, show=False)
    time.sleep(1)
    log(rsum('A'))
    log(rsum('B'))
    stop(a, b)
    verify(range(1, 21), 50)


def killrecv():
    prepare('演练 1：kill -9 正在消费的 receiver（20 块表 × 150 条 = 3000 条，网关每秒 400 条）')
    a = spawn('receiver', 'A', '-', '4')          # 每条慢 4 ms，处理不过网关的 400 条/秒，制造积压
    time.sleep(3)
    b = spawn('receiver', 'B', '-', '4')          # B 后注册，两个分区都是待命
    time.sleep(3)
    log('活跃消费者（A 先注册，两个分区都由 A 消费）：', active_consumers())
    g = spawn('gateway', '1', '20', '150', '400', 'k')
    time.sleep(5)
    q = qstat()
    s = rstat('A')
    log(f'kill -9 receiver A（此时已写 {s.get("new")} 条；队列 unacked：'
        f'{ {k[-2:]: v[2] for k, v in q.items() if k in PARTS} }）')
    a.send_signal(signal.SIGKILL)
    a.wait()
    for _ in range(3):
        time.sleep(1)
        log('  活跃消费者：', active_consumers())
    g.wait()
    log(gsum('k'))
    wait_rows(3000, show=False)
    time.sleep(1)
    log(rsum('A') + '（被杀前最后一次记录）')
    log(rsum('B'))
    stop(b)
    verify(range(1, 21), 150)


def killleader(mode=''):
    """mode：''  = 网关、receiver 随机连；'pin' = 网关连在被杀节点上；
    'both' = 网关和 p1 的活跃 receiver（B）都连在被杀节点上；'both5s' = 同上，另用 policy 把
    consumer-disconnected-timeout 设为 5 秒"""
    desc = {'': '', 'pin': '；网关连在这个节点上', 'both': '；网关和 receiver B 都连在这个节点上',
            'both5s': '；网关和 receiver B 都连在这个节点上；policy consumer-disconnected-timeout = 5000'}[mode]
    prepare('演练 2：kill -9 分区 p0 的 leader 所在节点（20 块表 × 300 条 = 6000 条，网关每秒 200 条）' + desc)
    if mode == 'both5s':
        out = ctl(1, 'set_policy', 't12-dto', '^meter\\.readings\\.',
                  '{"consumer-disconnected-timeout":5000}', '--apply-to', 'queues')
        time.sleep(2)
        eff = any_ctl('list_queues', 'name', 'effective_policy_definition', '--no-table-headers')
        log('policy 生效：', ' '.join(l for l in eff.splitlines() if 'p0' in l))
    L = leaders()
    log('leader：', L)
    victim = int(L[PARTS[0]].split('@')[0][1:])
    vport = 5680 + victim
    other = [p for p in PORTS if p != vport][0]
    if mode in ('both', 'both5s'):
        a = spawn('receiver', 'A', PARTS[0], '0', str(other))
        b = spawn('receiver', 'B', PARTS[1], '0', str(vport))
    else:
        a = spawn('receiver', 'A', PARTS[0])
        b = spawn('receiver', 'B', PARTS[1])
    time.sleep(4)
    log(f"receiver A 连在端口 {rstat('A').get('node')}，receiver B 连在端口 {rstat('B').get('node')}；"
        f"活跃消费者：{active_consumers()}")
    g = spawn('gateway', '1', '20', '300', '200', 'L', str(vport) if mode else '0')
    time.sleep(8)
    log(f'kill -9 节点 r{victim}@vm；此时网关已 confirm {gstat("L").get("ok")} 条，连在端口 {gstat("L").get("node")}')
    t_kill = time.time()
    subprocess.run([CLUSTER, 'kill', str(victim)], capture_output=True)
    for i in range(6):
        time.sleep(3)
        q = qstat()
        log(f'  leader：{leaders()}；队列 (messages, ready, unacked)：'
            f'{ {k[-2:]: v[:3] for k, v in q.items() if k in PARTS} }'
            f'；数据库 {db_rows()} 行；网关已 confirm {gstat("L").get("ok")}')
    log(f'活跃消费者：{active_consumers()}')
    log(f'重启节点 r{victim}@vm（kill 后 {time.time() - t_kill:.0f} s）')
    subprocess.run([CLUSTER, 'start', str(victim)], capture_output=True, timeout=180)
    g.wait()
    log(gsum('L'))
    wait_rows(6000, show=False)
    log(f'全部入库（kill 后 {time.time() - t_kill:.0f} s）')
    stop(a, b)
    log(rsum('A'))
    log(rsum('B'))
    log('重启后 leader：', leaders())
    verify(range(1, 21), 300)
    if mode == 'both5s':
        ctl(1, 'clear_policy', 't12-dto')


def memalarm():
    prepare('演练 3：内存告警（r2 的水位调到 absolute 50 MB；20 块表 × 200 条 = 4000 条，网关每秒 200 条）')
    a = spawn('receiver', 'A', PARTS[0])
    b = spawn('receiver', 'B', PARTS[1])
    time.sleep(4)
    g = spawn('gateway', '1', '20', '200', '200', 'M')
    time.sleep(5)
    log(f'r2 设置内存水位 absolute 50MB；网关已 confirm {gstat("M").get("ok")}')
    ctl(2, 'set_vm_memory_high_watermark', 'absolute', '50MB')
    t_set = time.time()
    for i in range(4):
        time.sleep(2.5)
        conns = any_ctl('list_connections', 'client_properties', 'state', '--no-table-headers', timeout=30)
        states = []
        for l in conns.splitlines():
            if 'gateway-' in l or 'receiver-' in l:
                nm = 'gateway' if 'gateway-' in l else ('receiver-A' if 'receiver-A' in l else 'receiver-B')
                states.append(f'{nm}={l.split()[-1]}')
        log(f'  连接状态：{"、".join(sorted(states))}；网关已 confirm {gstat("M").get("ok")}；数据库 {db_rows()} 行')
    log('告警：' + ' '.join(any_ctl('eval', 'rabbit_alarm:get_alarms().').split()))
    log('r2 恢复内存水位 0.6')
    ctl(2, 'set_vm_memory_high_watermark', '0.6')
    g.wait()
    s = gstat('M')
    ev = [(e, round(t - t_set, 1)) for e, t in s.get('blocked', [])]
    log(gsum('M') + f'；blocked 事件（相对设置水位的秒数）：{ev}')
    wait_rows(4000, show=False)
    time.sleep(1)
    log(rsum('A'))
    log(rsum('B'))
    stop(a, b)
    verify(range(1, 21), 200)
    log('告警核对：' + ' '.join(any_ctl('eval', 'rabbit_alarm:get_alarms().').split()))


def poison(outage=6):
    prepare(f'演练 4：毒消息 + 数据库暂时不可用 {outage} 秒（20 块表 × 30 条 = 600 条，外加 2 条毒消息）')
    a = spawn('receiver', 'A', PARTS[0])
    b = spawn('receiver', 'B', PARTS[1])
    time.sleep(4)
    c = pika.BlockingConnection(params([5681]))
    ch = c.channel()
    ch.confirm_delivery()
    P = pika.BasicProperties(delivery_mode=2)
    ch.basic_publish('meter.in', 'm5', b'{not json', P)                                    # 格式错误：永久性失败
    bad = {'meter': 'm6', 'ts': BASE_TS - 900, 'energy_kwh': None, 'seq': -1}
    ch.basic_publish('meter.in', 'm6', json.dumps(bad).encode(), P)                         # 写库必然失败，但被当成暂时性
    log('发了 2 条毒消息：m5 的格式错误；m6 的 energy_kwh 为空（数据库 NOT NULL 约束失败，receiver 当成暂时性错误退回）')
    open(DBDOWN, 'w').close()
    log(f'数据库"不可用"开始（{outage} 秒）')
    gw_t = time.time()
    gateway(1, 20, 30, name='P')
    time.sleep(max(0, outage - (time.time() - gw_t)))
    os.remove(DBDOWN)
    log('数据库恢复')
    if outage <= 10:
        wait_rows(600, show=False)
    time.sleep(12)
    log(rsum('A'))
    log(rsum('B'))
    stop(a, b)
    verify(range(1, 21), 30)
    try:
        c.close()
    except Exception:
        pass
    c = pika.BlockingConnection(params([5681]))    # 上面那条连接闲置太久，心跳已超时；重新开一条
    ch = c.channel()
    log('停车场：')
    reasons = {}
    while True:
        m, p, body = ch.basic_get('meter.parking', auto_ack=True)
        if m is None:
            break
        h = p.headers or {}
        d = (h.get('x-death') or [{}])[0]
        reasons[h.get('x-first-death-reason')] = reasons.get(h.get('x-first-death-reason'), 0) + 1
        if sum(reasons.values()) > 4:
            continue
        log(f"  {body[:40]!r}：x-first-death-reason={h.get('x-first-death-reason')}，"
            f"x-death={ {k: d.get(k) for k in ('reason', 'queue', 'count')} }，x-delivery-count={h.get('x-delivery-count')}")
    log(f'停车场共 {sum(reasons.values())} 条，按原因：{reasons}')
    c.close()


def backfill(mode='async'):
    N_M, PER = 100, 1000
    kind = '异步 confirm（每个网关最多 500 条在途）' if mode == 'async' else '同步 confirm（逐条等）'
    prepare(f'演练 5：补传 10 万条（{N_M} 块表 × {PER} 条，4 个网关进程各负责 25 块表，不限速，{kind}）')
    a = spawn('receiver', 'A', PARTS[0])
    b = spawn('receiver', 'B', PARTS[1])
    time.sleep(4)
    if mode == 'async':
        gs = [spawn('agateway', str(1 + 25 * i), '25', str(PER), f'B{i}') for i in range(4)]
    else:
        gs = [spawn('gateway', str(1 + 25 * i), '25', str(PER), '0', f'B{i}') for i in range(4)]
    peak = 0
    t_pub_end = None
    curve = []
    it = 0
    while True:
        time.sleep(2)
        it += 1
        ok = sum(gstat(f'B{i}').get('ok') or 0 for i in range(4))
        rows = db_rows()
        log(f'  已 confirm {ok:6d}；数据库 {rows:6d} 行；积压（已 confirm − 已入库）约 {ok - rows:6d}')
        peak = max(peak, ok - rows)
        curve.append((round(now(), 1), ok, rows))
        if it % 4 == 2:                               # broker 很忙时一次 rabbitmqctl 要好几秒，所以隔几轮才查一次
            t_q = now()
            q = qstat()
            ready = sum(v[1] for k, v in q.items() if k in PARTS)
            unacked = sum(v[2] for k, v in q.items() if k in PARTS)
            log(f'  [rabbitmqctl，{t_q:.1f}s 发出、耗时 {now() - t_q:.1f}s] ready {ready}、unacked {unacked}')
        if t_pub_end is None and all(p.poll() is not None for p in gs):
            t_pub_end = now()
        if rows >= N_M * PER:
            break
    ends = [gstat(f'B{i}').get('t_end') for i in range(4)]
    starts = [gstat(f'B{i}').get('t_start') for i in range(4)]
    if all(ends):
        log(f'网关发布耗时（第一个开始到最后一个收齐 confirm）：{max(ends) - min(starts):.1f} s，'
            f'约 {N_M * PER / (max(ends) - min(starts)):.0f} 条/秒')
    json.dump(curve, open(os.path.join(D, f'backfill-{mode}.curve.json'), 'w'))
    for i in range(4):
        log(gsum(f'B{i}'))
    t_all = now()
    stop(a, b)                                    # 先停 receiver，让它写出最终统计
    log(rsum('A'))
    log(rsum('B'))
    log(f'全部入库于 {t_all:.1f}s；积压峰值（2 s 采样）约 {peak}')
    verify(range(1, N_M + 1), PER)


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else ''
    if cmd == 'receiver':
        receiver(sys.argv[2], sys.argv[3] if len(sys.argv) > 3 and sys.argv[3] != '-' else None,
                 int(sys.argv[4]) if len(sys.argv) > 4 else 0, int(sys.argv[5]) if len(sys.argv) > 5 else 0)
    elif cmd == 'gateway':
        gateway(int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4]), int(sys.argv[5]) if len(sys.argv) > 5 else 0,
                sys.argv[6] if len(sys.argv) > 6 else 'gw', int(sys.argv[7]) if len(sys.argv) > 7 else 0)
    elif cmd == 'agateway':
        agateway(int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4]), sys.argv[5] if len(sys.argv) > 5 else 'agw')
    elif cmd == 'backfill':
        backfill(sys.argv[2] if len(sys.argv) > 2 else 'async')
    elif cmd == 'killleader':
        killleader(sys.argv[2] if len(sys.argv) > 2 else '')
    elif cmd == 'poison':
        poison(int(sys.argv[2]) if len(sys.argv) > 2 else 6)
    elif cmd in ('baseline', 'killrecv', 'memalarm'):
        globals()[cmd]()
    else:
        sys.exit(__doc__)
