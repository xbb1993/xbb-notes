#!/usr/bin/env python3
"""专题 10 补充实验：x-expires（队列过期）
用法：python3 t10b.py [publish|consumer|redeclare|passive|all] [classic|quorum]
  publish   ：一直往队列发消息，队列照样过期；过期后消息不进死信，新发布变成不可路由
  consumer  ：挂着消费者时队列不过期；消费者走后才开始计时
  redeclare ：重新声明队列会不会续期
  passive   ：被动声明（只检查队列在不在）会不会续期
观察队列用 rabbitmqctl list_queues（只读信息，不会续期）；本地设 RMQCTL="docker exec rmq rabbitmqctl"。
连接本机 5672（本地用 docker 跑 rabbitmq:4.4-management 并映射 5672 即可）。
"""
import os, sys, time, subprocess
import warnings
warnings.filterwarnings('ignore')
import pika
from pika.exceptions import ChannelClosedByBroker, UnroutableError

PARAMS = pika.ConnectionParameters('localhost', 5672)
EX, Q, DLX, DLQ = 't10x.ex', 't10x.q', 't10x.dlx', 't10x.dlq'
EXPIRES = 3000
QTYPE = sys.argv[2] if len(sys.argv) > 2 else 'classic'
RMQCTL = os.environ.get('RMQCTL', '/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl').split()


def count(q):
    """用 rabbitmqctl 查：存在返回消息数，不存在返回 None。不经过 AMQP，不会给队列续期"""
    out = subprocess.run(RMQCTL + ['-q', 'list_queues', 'name', 'messages', '--no-table-headers'],
                         capture_output=True, text=True).stdout
    for line in out.splitlines():
        p = line.split()
        if len(p) == 2 and p[0] == q:
            return int(p[1])
    return None


def passive(conn, q):
    """被动声明：存在返回消息数，不存在返回 None（404 只关这个 channel）"""
    ch = conn.channel()
    try:
        n = ch.queue_declare(q, passive=True).method.message_count
        ch.close()
        return n
    except ChannelClosedByBroker:
        return None


def setup(conn):
    ch = conn.channel()
    for q in (Q, DLQ):
        ch.queue_delete(q)
    ch.exchange_declare(EX, 'direct', durable=True)
    ch.exchange_declare(DLX, 'fanout', durable=True)
    ch.queue_declare(DLQ, durable=True)
    ch.queue_bind(DLQ, DLX)
    declare(ch)
    ch.close()


def declare(ch):
    ch.queue_declare(Q, durable=True, arguments={
        'x-expires': EXPIRES, 'x-dead-letter-exchange': DLX, 'x-queue-type': QTYPE})
    ch.queue_bind(Q, EX, routing_key='m1')


def publish_mode():
    print(f'== publish（{QTYPE}）：队列 x-expires={EXPIRES} ms，配了死信交换机；不挂消费者，每 0.5 s 发一条（confirm + mandatory）')
    conn = pika.BlockingConnection(PARAMS)
    setup(conn)
    pub = conn.channel()
    pub.confirm_delivery()
    t0 = time.time()
    for i in range(1, 15):
        time.sleep(0.5)
        try:
            pub.basic_publish(EX, 'm1', f'reading-{i}'.encode(),
                              pika.BasicProperties(delivery_mode=2), mandatory=True)
            r = '已 ack，进了队列'
        except UnroutableError:
            r = '被退回（312 NO_ROUTE，没有队列可去），随后仍收到 ack'
        n = count(Q)
        qs = '队列不存在' if n is None else f'队列在，{n} 条'
        print(f'  {time.time()-t0:4.1f}s 发第 {i:2d} 条：{r}；{qs}；死信队列 {count(DLQ)} 条')
    conn.close()


def consumer_mode():
    print(f'== consumer（{QTYPE}）：x-expires={EXPIRES} ms，挂一个消费者 6 s 后取消')
    conn = pika.BlockingConnection(PARAMS)
    setup(conn)
    ch = conn.channel()
    tag = ch.basic_consume(Q, lambda c, m, p, b: c.basic_ack(m.delivery_tag))
    t0 = time.time()
    cancelled = None
    while time.time() - t0 < 12:
        conn.process_data_events(time_limit=1)
        el = time.time() - t0
        if cancelled is None and el >= 6:
            ch.basic_cancel(tag)
            cancelled = el
            print(f'  {el:4.1f}s 取消消费者')
        n = count(Q)
        print(f'  {el:4.1f}s ' + ('队列不存在' if n is None else '队列在'))
        if n is None:
            break
    conn.close()


def redeclare_mode():
    print(f'== redeclare（{QTYPE}）：x-expires={EXPIRES} ms，每 2 s 重新声明一次，共 4 次，之后不再声明')
    conn = pika.BlockingConnection(PARAMS)
    setup(conn)
    ch = conn.channel()
    t0 = time.time()
    k = 0
    while time.time() - t0 < 14:
        time.sleep(1)
        el = time.time() - t0
        if k < 4 and el >= 2 * (k + 1):
            declare(ch)
            k += 1
            print(f'  {el:4.1f}s 第 {k} 次重新声明')
        n = count(Q)
        print(f'  {el:4.1f}s ' + ('队列不存在' if n is None else '队列在'))
        if n is None:
            break
    conn.close()


def passive_mode():
    print(f'== passive（{QTYPE}）：x-expires={EXPIRES} ms，每 2 s 被动声明一次，共 4 次，之后不再声明')
    conn = pika.BlockingConnection(PARAMS)
    setup(conn)
    t0 = time.time()
    k = 0
    while time.time() - t0 < 14:
        time.sleep(1)
        el = time.time() - t0
        if k < 4 and el >= 2 * (k + 1):
            r = passive(conn, Q)
            k += 1
            print(f'  {el:4.1f}s 第 {k} 次被动声明：' + ('404，队列已不存在' if r is None else '队列在'))
        n = count(Q)
        print(f'  {el:4.1f}s ' + ('队列不存在' if n is None else '队列在'))
        if n is None:
            break
    conn.close()


if __name__ == '__main__':
    mode = sys.argv[1] if len(sys.argv) > 1 else 'all'
    for name, fn in (('publish', publish_mode), ('consumer', consumer_mode),
                     ('redeclare', redeclare_mode), ('passive', passive_mode)):
        if mode in (name, 'all'):
            fn()
