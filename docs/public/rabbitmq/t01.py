"""拓扑与投递状态演示（RabbitMQ 4.4.1 + pika）：声明交换机、队列、绑定，发布一条电表读数并手动确认，
途中用 rabbitmqctl 列出交换机、绑定、队列状态、连接、channel、消费者。
专题 2 用其中的交换机/绑定列表说明默认交换机；专题 5 用其中的队列状态说明投递与确认。所有名称与数据均为虚构。"""
import json, subprocess, time, os, shlex
import pika

# 云端：直接调用解压目录里的 rabbitmqctl；本地 Docker：RMQCTL="docker exec rmq rabbitmqctl"
CTL = shlex.split(os.environ.get("RMQCTL", "/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl"))


def ctl(title, *args):
    out = subprocess.run([*CTL, "-q", *args], capture_output=True, text=True).stdout
    print(f"\n--- {title}: rabbitmqctl {' '.join(args)}")  # noqa
    print(out.rstrip())


def connect(name):
    params = pika.ConnectionParameters("localhost", client_properties={"connection_name": name})
    return pika.BlockingConnection(params)


# 0. 清理上次残留
c = connect("setup"); ch = c.channel()
ch.queue_delete("meter.readings"); ch.exchange_delete("meter"); c.close()

# 1. 网关与 receiver 各自建立一条连接、一个 channel
gw_conn = connect("gateway"); gw_ch = gw_conn.channel()
rc_conn = connect("receiver"); rc_ch = rc_conn.channel()

# 2. 声明拓扑：交换机 meter、队列 meter.readings、绑定（routing key = reading）
gw_ch.exchange_declare("meter", exchange_type="direct", durable=True)
gw_ch.queue_declare("meter.readings", durable=True)
gw_ch.queue_bind("meter.readings", "meter", routing_key="reading")

ctl("A1 交换机（只看自定义的和默认交换机）", "list_exchanges", "name", "type", "durable")
ctl("A2 绑定", "list_bindings", "source_name", "destination_name", "routing_key")
ctl("A3 队列", "list_queues", "name", "type", "durable", "messages_ready", "messages_unacknowledged", "consumers")

# 3. 网关发布 reading-1
reading = {"meter": "m1", "ts": "2026-12-01T00:15:00Z", "energy_kwh": 1000.5}
props = pika.BasicProperties(content_type="application/json", delivery_mode=2,
                             message_id="m1-20261201T0015", timestamp=int(time.time()))
gw_ch.basic_publish(exchange="meter", routing_key="reading", body=json.dumps(reading), properties=props)
time.sleep(0.5)
ctl("B 发布后、还没有消费者", "list_queues", "name", "messages_ready", "messages_unacknowledged", "consumers")

# 4. receiver 以推送方式订阅（手动确认），在回调里先看状态再确认
state = {"done": False}


def on_message(ch, method, properties, body):
    print("\n>>> receiver 收到：", body.decode())
    print(">>> routing_key =", method.routing_key, "| exchange =", method.exchange,
          "| delivery_tag =", method.delivery_tag, "| redelivered =", method.redelivered)
    print(">>> 属性：content_type =", properties.content_type, "| delivery_mode =", properties.delivery_mode,
          "| message_id =", properties.message_id)
    ctl("C 已推给 receiver、尚未确认", "list_queues", "name", "messages_ready", "messages_unacknowledged", "consumers")
    ctl("C2 连接", "list_connections", "name", "channels", "channel_max")
    ctl("C3 channel", "list_channels", "name", "consumer_count", "messages_unacknowledged", "prefetch_count")
    ctl("C4 消费者", "list_consumers", "queue_name", "consumer_tag", "ack_required", "prefetch_count")
    ch.basic_ack(method.delivery_tag)       # 写库成功后才确认（这里省略写库）
    state["done"] = True


rc_ch.basic_consume("meter.readings", on_message, auto_ack=False)
while not state["done"]:
    rc_conn.process_data_events(time_limit=1)
time.sleep(0.5)
ctl("D 确认之后", "list_queues", "name", "messages_ready", "messages_unacknowledged", "consumers")
ctl("E 队列由哪个 Erlang 进程负责", "list_queues", "name", "pid")

gw_conn.close(); rc_conn.close()
