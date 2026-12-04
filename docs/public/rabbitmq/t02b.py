"""专题 2 补充实验（实验 9、10）。名称与数据均为虚构。
实验 9：同一条读数要给"入库"和"告警"两个服务。方案一：一个队列 + 两个消费者；方案二：交换机 + 两个队列。
实验 10：一个队列被三条 topic 绑定同时命中时收到几份。"""
import json, os, shlex, subprocess, time
import pika

CTL = shlex.split(os.environ.get("RMQCTL", "/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl"))

conn = pika.BlockingConnection(pika.ConnectionParameters("localhost"))
ch = conn.channel()
for q in ["meter.readings", "meter.alerts"]:
    ch.queue_delete(q)
ch.exchange_delete("meter")


def readings(n):
    return [json.dumps({"meter": "m1", "seq": i}) for i in range(1, n + 1)]


def run(consumers, publish, seconds=2):
    """先注册消费者，再发布，再收消息。"""
    got = {name: [] for name, _ in consumers}
    for name, q in consumers:
        def cb(c, m, p, body, name=name):
            got[name].append(json.loads(body)["seq"]); c.basic_ack(m.delivery_tag)
        ch.basic_consume(q, cb)
    publish()
    end = time.time() + seconds
    while time.time() < end:
        conn.process_data_events(time_limit=0.2)
    return got


print("== 方案一：一个队列 meter.readings，入库服务和告警服务都订阅它")
ch.queue_declare("meter.readings", durable=True)
got = run([("入库服务", "meter.readings"), ("告警服务", "meter.readings")],
          lambda: [ch.basic_publish("", "meter.readings", b) for b in readings(10)])   # 默认交换机
for k, v in got.items():
    print(f"{k} 收到 seq：{v}")

ch.close(); ch = conn.channel()
ch.queue_delete("meter.readings")
print("\n== 方案二：topic 交换机 meter，两个服务各自一个队列并绑定 meter.*.reading")
ch.exchange_declare("meter", "topic", durable=True)
for q in ["meter.readings", "meter.alerts"]:
    ch.queue_declare(q, durable=True)
    ch.queue_bind(q, "meter", "meter.*.reading")
got = run([("入库服务", "meter.readings"), ("告警服务", "meter.alerts")],
          lambda: [ch.basic_publish("meter", "meter.m1.reading", b) for b in readings(10)])  # 每条只发一次
for k, v in got.items():
    print(f"{k} 收到 seq：{v}")

print("\n== 实验 10：一个队列被三条绑定同时命中")
ch.queue_delete("q.dup"); ch.exchange_delete("meter.topic2")
ch.exchange_declare("meter.topic2", "topic", durable=True); ch.queue_declare("q.dup", durable=True)
for k in ["meter.#", "meter.*.reading", "meter.m1.*"]:
    ch.queue_bind("q.dup", "meter.topic2", k)
ch.confirm_delivery(); ch.basic_publish("meter.topic2", "meter.m1.reading", b"r1")
out = subprocess.run([*CTL, "-q", "list_queues", "name", "messages"], capture_output=True, text=True).stdout
print("绑定：meter.# / meter.*.reading / meter.m1.* → q.dup；发 1 条 meter.m1.reading 后：",
      [l for l in out.splitlines() if l.startswith("q.dup")])
ch.queue_delete("q.dup"); ch.exchange_delete("meter.topic2")
conn.close()
