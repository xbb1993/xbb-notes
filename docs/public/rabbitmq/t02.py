"""专题 2 实验：路由、不可路由消息、mandatory、备用交换机（RabbitMQ 4.4.1 + pika）。名称与数据均为虚构。"""
import json, logging, os, shlex, subprocess, time
import pika
from pika.exceptions import UnroutableError, ChannelClosedByBroker

CTL = shlex.split(os.environ.get("RMQCTL", "/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl"))


def ctl(*args):
    return subprocess.run([*CTL, "-q", *args], capture_output=True, text=True).stdout.rstrip()


def counts(*queues):
    rows = dict(l.split("\t")[:2] for l in ctl("list_queues", "name", "messages").splitlines()[1:])
    return {q: rows.get(q) for q in queues}


conn = pika.BlockingConnection(pika.ConnectionParameters("localhost"))
ch = conn.channel()
for q in ["meter.readings", "meter.unrouted.q", "q.all", "q.reading", "q.m1", "q.alarm", "q.copy1", "q.copy2"]:
    ch.queue_delete(q)
for x in ["meter", "meter.unrouted", "meter.topic", "meter.fan"]:
    ch.exchange_delete(x)
ctl("clear_policy", "AE")

ch.exchange_declare("meter", "direct", durable=True)
ch.queue_declare("meter.readings", durable=True)
ch.queue_bind("meter.readings", "meter", "reading")
ch.confirm_delivery()          # 开启 publisher confirm：broker 每条都回 ack/nack
body = json.dumps({"meter": "m1", "ts": "2026-12-01T00:30:00Z", "energy_kwh": 1001.2})

print("== 实验 1：routing key 写错（raeding），不设 mandatory，开启 confirm")
ch.basic_publish("meter", "raeding", body)      # 没抛异常 = 收到了 basic.ack
print("basic_publish 正常返回（收到 ack）；队列消息数：", counts("meter.readings"))

print("\n== 实验 2：同样写错，设 mandatory=True")
try:
    ch.basic_publish("meter", "raeding", body, mandatory=True)
except UnroutableError as e:
    m = e.messages[0]
    print("被退回：reply_code =", m.method.reply_code, "| reply_text =", m.method.reply_text,
          "| routing_key =", m.method.routing_key)

print("\n== 实验 3：用 policy 给 meter 配备用交换机（AE），再发写错的消息（mandatory=True）")
ch.exchange_declare("meter.unrouted", "fanout", durable=True)
ch.queue_declare("meter.unrouted.q", durable=True)
ch.queue_bind("meter.unrouted.q", "meter.unrouted")
print(ctl("set_policy", "AE", "^meter$", '{"alternate-exchange":"meter.unrouted"}', "--apply-to", "exchanges"))
time.sleep(1)
ch.basic_publish("meter", "raeding", body, mandatory=True)
print("没有被退回；队列消息数：", counts("meter.readings", "meter.unrouted.q"))
ctl("clear_policy", "AE")

print("\n== 实验 4：去向在发布那一刻决定——先发 alarm，再补绑定")
ch.basic_publish("meter", "alarm", body)
ch.queue_declare("q.alarm", durable=True)
ch.queue_bind("q.alarm", "meter", "alarm")
print("补绑定后 q.alarm 消息数：", counts("q.alarm"))

print("\n== 实验 5：fanout 一条消息进两个队列，消费掉其中一份，另一份还在")
ch.exchange_declare("meter.fan", "fanout", durable=True)
for q in ["q.copy1", "q.copy2"]:
    ch.queue_declare(q, durable=True); ch.queue_bind(q, "meter.fan")
ch.basic_publish("meter.fan", "", body)
mf, _, _ = ch.basic_get("q.copy1"); ch.basic_ack(mf.delivery_tag)
print("消费 q.copy1 后：", counts("q.copy1", "q.copy2"))

print("\n== 实验 6：topic 通配符")
ch.exchange_declare("meter.topic", "topic", durable=True)
binds = {"q.all": "meter.#", "q.reading": "meter.*.reading", "q.m1": "meter.m1.*"}
for q, pat in binds.items():
    ch.queue_declare(q, durable=True); ch.queue_bind(q, "meter.topic", pat)
for key in ["meter.m1.reading", "meter.reading", "meter.m1.reading.raw", "meter"]:
    before = counts(*binds)
    try:
        ch.basic_publish("meter.topic", key, body, mandatory=True)
    except UnroutableError:
        pass
    after = counts(*binds)
    hit = [f"{q}({binds[q]})" for q in binds if after[q] != before[q]]
    print(f"routing key {key!r:24} -> {hit if hit else '无匹配，被退回'}")

print("\n== 实验 7：默认交换机")
ch.basic_publish("", "meter.readings", body)
print("发给默认交换机、routing key=队列名，队列消息数：", counts("meter.readings"))
try:
    ch.queue_bind("meter.readings", "", "other-key")
except ChannelClosedByBroker as e:
    print("尝试在默认交换机上加绑定：", e.reply_code, e.reply_text)

print("\n== 实验 8：声明的幂等与冲突")
for desc, f in [("同名交换机换类型 fanout", lambda c: c.exchange_declare("meter", "fanout", durable=True)),
                ("同名同参数重复声明", lambda c: c.exchange_declare("meter", "direct", durable=True)),
                ("被动声明一个不存在的交换机", lambda c: c.exchange_declare("nope", "direct", passive=True))]:
    c = conn.channel()
    try:
        f(c); print(desc, "-> 成功；channel 仍打开:", c.is_open)
    except ChannelClosedByBroker as e:
        print(desc, "->", e.reply_code, e.reply_text, "| 连接仍打开:", conn.is_open)
conn.close()
