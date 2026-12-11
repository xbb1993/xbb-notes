#!/usr/bin/env python3
"""速览 13：AMQP 1.0 的结算结果（outcome）会不会计入投递次数
quorum 队列 x-delivery-limit = 2，配了死信队列。用 AMQP 1.0 消费者对同一条消息反复：
  released   → 退回（相当于 0-9-1 的 nack + requeue）
  modified   → modified{delivery-failed=true, undeliverable-here=false}（"这次失败了，请重投"）
  rejected   → 拒收（相当于 reject + requeue=false）
看它第几次后进死信队列。
依赖：pip install rabbitmq-amqp-python-client pika；broker 在本机 5672；本地设 RMQCTL="docker exec rmq rabbitmqctl"。
用法：python3 t13b.py released|modified|rejected
"""
import sys, threading, time, warnings
warnings.filterwarnings('ignore')
import pika
from rabbitmq_amqp_python_client import AMQPMessagingHandler, Environment
from rabbitmq_amqp_python_client.qpid.proton import Delivery

MODE = sys.argv[1] if len(sys.argv) > 1 else 'released'
Q, DLQ = 't13b.q', 't13b.dlq'

c = pika.BlockingConnection(pika.ConnectionParameters('localhost'))
ch = c.channel()
for q in (Q, DLQ):
    ch.queue_delete(q)
ch.queue_declare(DLQ, durable=True)
ch.queue_declare(Q, durable=True, arguments={'x-queue-type': 'quorum', 'x-delivery-limit': 2,
                                             'x-dead-letter-exchange': '', 'x-dead-letter-routing-key': DLQ})
ch.basic_publish('', Q, b'reading-1', pika.BasicProperties(delivery_mode=2))
print(f'== {MODE}：quorum 队列 x-delivery-limit = 2，发了 1 条')

seen = []


class H(AMQPMessagingHandler):
    def on_amqp_message(self, event):
        ann = event.message.annotations or {}
        seen.append(ann.get('x-delivery-count'))
        n = len(seen)
        print(f'  第 {n} 次收到，消息注解 x-delivery-count = {ann.get("x-delivery-count")}')
        if MODE == 'released':
            self.delivery_context.requeue(event)
        elif MODE == 'rejected':
            self.delivery_context.discard(event)
        else:
            d = event.delivery
            d.local.failed = True
            d.local.undeliverable = False
            d.update(Delivery.MODIFIED)
            d.settle()


env = Environment('amqp://guest:guest@localhost:5672/')
conn = env.connection()
conn.dial()
consumer = conn.consumer(f'/queues/{Q}', message_handler=H())
t = threading.Thread(target=consumer.run, daemon=True)
t.start()
time.sleep(4)
consumer.stop()
time.sleep(1)
import os, subprocess
ctl = os.environ.get('RMQCTL', '/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl').split()
out = subprocess.run(ctl + ['-q', 'list_queues', 'name', 'messages', '--no-table-headers'], capture_output=True, text=True).stdout
cnt = dict(l.split() for l in out.splitlines() if l.startswith('t13b.'))
print(f'  4 秒内共收到 {len(seen)} 次；源队列 {cnt.get(Q)} 条（含未确认），死信队列 {cnt.get(DLQ)} 条')
c.close()
os._exit(0)
