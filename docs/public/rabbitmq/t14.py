#!/usr/bin/env python3
"""速览 14：其他队列类型与消息特性
用法：python3 t14.py stream|retention|priority|sac|headers|all
  stream    ：stream 队列按偏移量读，两个消费者各自从头读一遍，消息不会被删
  retention ：stream 的保留策略按"段文件"删除，不是按条
  priority  ：quorum 队列的优先级（4.3 起 32 级严格优先，没带优先级的按 4）
  sac       ：quorum 队列单活消费者 + 消费者优先级：高优先级的后来者抢占
  headers   ：headers 交换机 x-match 的 all / all-with-x
broker 在本机 5672；会删除并重建 t14. 开头的队列和交换机。本地设 RMQCTL="docker exec rmq rabbitmqctl"。
"""
import os, subprocess, sys, time, warnings
warnings.filterwarnings('ignore')
import pika

CTL = os.environ.get('RMQCTL', '/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl').split()


def conn():
    return pika.BlockingConnection(pika.ConnectionParameters('localhost'))


def read_stream(ch, q, offset, limit=20, wait=1.0):
    """从 offset 开始读，最多 limit 条，wait 秒内没有新消息就停"""
    got = []
    ch.basic_qos(prefetch_count=100)                      # stream 消费必须设 prefetch
    for m, p, b in ch.consume(q, arguments={'x-stream-offset': offset}, inactivity_timeout=wait):
        if m is None:
            break
        got.append(((p.headers or {}).get('x-stream-offset'), b.decode()))
        ch.basic_ack(m.delivery_tag)                      # 必须确认（只用来补发额度，不会删除消息）
        if len(got) >= limit:
            break
    ch.cancel()
    return got


def stream():
    print('== stream：发 5 条，再用不同的起点读')
    c = conn(); ch = c.channel()
    ch.queue_delete('t14.s')
    ch.queue_declare('t14.s', durable=True, arguments={'x-queue-type': 'stream'})
    for i in range(1, 6):
        ch.basic_publish('', 't14.s', f'reading-{i}'.encode(), pika.BasicProperties(delivery_mode=2))
    time.sleep(0.5)
    for who, off in (('消费者甲', 'first'), ('消费者乙', 'first'), ('消费者丙', 3)):
        got = read_stream(c.channel(), 't14.s', off)
        print(f'  {who} 从 {off!r} 读：{[g[1] for g in got]}，偏移量 {[g[0] for g in got]}')
    ch2 = c.channel()
    ch2.basic_qos(prefetch_count=100)
    seen = []
    tag = ch2.basic_consume('t14.s', lambda c_, m, p, b: (seen.append(b.decode()), c_.basic_ack(m.delivery_tag)),
                            arguments={'x-stream-offset': 'next'})
    c.process_data_events(time_limit=1)
    print(f'  消费者丁 从 \'next\' 订阅，1 秒内收到：{seen}')
    ch.basic_publish('', 't14.s', b'reading-6', pika.BasicProperties(delivery_mode=2))
    c.process_data_events(time_limit=1)
    print(f'  再发 reading-6 后，消费者丁收到：{seen}')
    ch2.basic_cancel(tag)
    out = subprocess.run(CTL + ['-q', 'list_queues', 'name', 'messages', 'messages_ready', '--no-table-headers'],
                         capture_output=True, text=True).stdout
    print('  rabbitmqctl list_queues：', [l for l in out.splitlines() if l.startswith('t14.s')])
    c.close()


def retention():
    print('== retention：x-max-length-bytes = 10000，段文件上限 4096 字节（允许的最小值），每条约 100 字节，发 500 条')
    c = conn(); ch = c.channel()
    ch.queue_delete('t14.r')
    ch.queue_declare('t14.r', durable=True, arguments={'x-queue-type': 'stream', 'x-max-length-bytes': 10000,
                                                       'x-stream-max-segment-size-bytes': 4096})
    for i in range(1, 501):
        ch.basic_publish('', 't14.r', f'reading-{i:03d}-'.encode() + b'.' * 88, pika.BasicProperties(delivery_mode=2))
    time.sleep(2)
    got = read_stream(c.channel(), 't14.r', 'first', limit=1000)
    print(f'  从 first 读到 {len(got)} 条：第一条偏移量 {got[0][0]}（{got[0][1][:11]}），最后一条偏移量 {got[-1][0]}')
    out = subprocess.run(CTL + ['-q', 'list_queues', 'name', 'messages', '--no-table-headers'], capture_output=True, text=True).stdout
    print('  rabbitmqctl list_queues：', [l for l in out.splitlines() if l.startswith('t14.r')])
    c.close()


def priority():
    print('== priority：quorum 队列，先发后取，看出队顺序')
    c = conn(); ch = c.channel()
    ch.queue_delete('t14.p')
    ch.queue_declare('t14.p', durable=True, arguments={'x-queue-type': 'quorum'})
    sent = [('不带优先级', None), ('优先级 1', 1), ('优先级 9', 9), ('优先级 0', 0), ('优先级 31', 31),
            ('优先级 40', 40), ('优先级 4', 4), ('优先级 5', 5), ('不带优先级-2', None), ('优先级 3', 3)]
    ch.confirm_delivery()
    for name, pr in sent:
        ch.basic_publish('', 't14.p', name.encode(), pika.BasicProperties(delivery_mode=2, priority=pr))
    print('  发出顺序：', [n for n, _ in sent])
    order = []
    while True:
        m, p, b = ch.basic_get('t14.p', auto_ack=True)
        if m is None:
            break
        order.append(b.decode())
    print('  取出顺序：', order)
    c.close()


def consumers():
    out = subprocess.run(CTL + ['-q', 'list_consumers', 'consumer_tag', 'active', 'activity_status', '--no-table-headers'],
                         capture_output=True, text=True).stdout
    return ' ；'.join(' '.join(l.split()) for l in out.splitlines() if l.startswith('t14-'))


def sac():
    print('== sac：quorum 队列单活消费者；A（优先级 0）先注册，B（优先级 10）后注册')
    c = conn(); ch = c.channel()
    ch.queue_delete('t14.sac')
    ch.queue_declare('t14.sac', durable=True, arguments={'x-queue-type': 'quorum', 'x-single-active-consumer': True})
    for i in range(1, 7):
        ch.basic_publish('', 't14.sac', f'm{i}'.encode())
    ca = conn(); cha = ca.channel(); cha.basic_qos(prefetch_count=2)
    held = []
    cha.basic_consume('t14.sac', lambda c_, m, p, b: held.append((m.delivery_tag, b.decode(), 'A')),
                      consumer_tag='t14-A', arguments={'x-priority': 0})
    ca.process_data_events(time_limit=1)
    print(f'  A 收到 {[h[1] for h in held]}（prefetch 2，故意不确认）；消费者：{consumers()}')
    cb = conn(); chb = cb.channel(); chb.basic_qos(prefetch_count=2)
    gotb = []
    chb.basic_consume('t14.sac', lambda c_, m, p, b: (gotb.append(b.decode()), c_.basic_ack(m.delivery_tag)),
                      consumer_tag='t14-B', arguments={'x-priority': 10})
    cb.process_data_events(time_limit=1); ca.process_data_events(time_limit=0.5)
    print(f'  B 注册后 1 秒：B 收到 {gotb}；A 手上仍是 {[h[1] for h in held]}；消费者：{consumers()}')
    for tag, body, _ in held:
        cha.basic_ack(tag)
    ca.process_data_events(time_limit=0.5); cb.process_data_events(time_limit=1)
    print(f'  A 确认手上的 2 条后：B 收到 {gotb}；A 共收到 {[h[1] for h in held]}；消费者：{consumers()}')
    for x in (ca, cb, c):
        x.close()


def headers():
    print('== headers：两条绑定，分别用 x-match = all 和 all-with-x，条件都是 x-region = east')
    c = conn(); ch = c.channel()
    ch.exchange_delete('t14.h')
    ch.exchange_declare('t14.h', 'headers')
    for q, mode in (('t14.h.all', 'all'), ('t14.h.allx', 'all-with-x')):
        ch.queue_delete(q)
        ch.queue_declare(q, durable=True)
        ch.queue_bind(q, 't14.h', arguments={'x-match': mode, 'x-region': 'east'})
    for name, h in (('带 x-region=east', {'x-region': 'east'}), ('带 x-region=west', {'x-region': 'west'}),
                    ('不带任何头', {})):
        ch.basic_publish('t14.h', '', name.encode(), pika.BasicProperties(headers=h))
    time.sleep(0.3)
    for q in ('t14.h.all', 't14.h.allx'):
        got = []
        while True:
            m, p, b = ch.basic_get(q, auto_ack=True)
            if m is None:
                break
            got.append(b.decode())
        print(f'  {q}（x-match = {"all" if q.endswith("all") else "all-with-x"}）收到：{got}')
    c.close()


if __name__ == '__main__':
    mode = sys.argv[1] if len(sys.argv) > 1 else 'all'
    for name in ('stream', 'retention', 'priority', 'sac', 'headers'):
        if mode in (name, 'all'):
            globals()[name]()
