"""专题 3 实验：classic 队列的持久化与磁盘结构（RabbitMQ 4.4.1 + pika）。名称与数据均为虚构。
用法：python3 t03.py prepare   # 建队列、写数据、看磁盘
      python3 t03.py tq        # 试声明非持久非独占队列
      python3 t03.py lat       # 测 confirm 延迟
      （之后 kill -9 broker 并重启）
      python3 t03.py after     # 看重启后剩下什么，再消费掉大消息看磁盘回收"""
import glob, os, shlex, subprocess, sys, time
import pika
from pika.exceptions import ChannelClosedByBroker, ConnectionClosedByBroker

CTL = shlex.split(os.environ.get("RMQCTL", "/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl"))
DATA = os.environ.get("RMQDATA", "/tmp/rmq/rabbitmq_server-4.4.1/var/lib/rabbitmq/mnesia/rabbit@vm")
VH = glob.glob(f"{DATA}/msg_stores/vhosts/*")[0]


def ctl(*args):
    return subprocess.run([*CTL, "-q", *args], capture_output=True, text=True).stdout.rstrip()


def du(path):
    return int(subprocess.run(["du", "-sb", path], capture_output=True, text=True).stdout.split()[0])


def sizes(tag):
    q = du(f"{VH}/queues")
    p = du(f"{VH}/msg_store_persistent")
    t = du(f"{VH}/msg_store_transient")
    print(f"[{tag:28}] 各队列目录合计 {q/1e6:7.2f} MB | 共享存储(持久) {p/1e6:7.2f} MB | 共享存储(临时) {t/1e6:7.2f} MB")


def queues():
    print(ctl("list_queues", "name", "durable", "messages"))


P = pika.BasicProperties(delivery_mode=2)   # persistent
T = pika.BasicProperties(delivery_mode=1)   # transient
SMALL = b"x" * 200
LARGE = b"y" * 8192
N = 1000

conn = pika.BlockingConnection(pika.ConnectionParameters("localhost"))
ch = conn.channel()

if sys.argv[1] == "prepare":
    for q in ["t3.small", "t3.large", "t3.fan1", "t3.fan2", "t3.fan3", "t3.transient_msgs", "t3.lat", "t3.tq"]:
        ch.queue_delete(q)
    ch.exchange_delete("t3.fan")
    time.sleep(2); sizes("清空后")

    ch.confirm_delivery()
    ch.queue_declare("t3.small", durable=True)
    for _ in range(N): ch.basic_publish("", "t3.small", SMALL, P)
    time.sleep(2); sizes("+1000 条 200B 持久消息")

    ch.queue_declare("t3.large", durable=True)
    for _ in range(N): ch.basic_publish("", "t3.large", LARGE, P)
    time.sleep(2); sizes("+1000 条 8KB 持久消息")

    ch.exchange_declare("t3.fan", "fanout", durable=True)
    for q in ["t3.fan1", "t3.fan2", "t3.fan3"]:
        ch.queue_declare(q, durable=True); ch.queue_bind(q, "t3.fan")
    for _ in range(N): ch.basic_publish("t3.fan", "", LARGE, P)
    time.sleep(2); sizes("+1000 条 8KB 进 3 个队列")

    ch.queue_declare("t3.transient_msgs", durable=True)
    for _ in range(N): ch.basic_publish("", "t3.transient_msgs", LARGE, T)
    time.sleep(2); sizes("+1000 条 8KB 临时消息")

    print("\n-- 小消息队列目录里的文件：")
    small_dirs = [d for d in glob.glob(f"{VH}/queues/*")]
    for d in small_dirs:
        files = sorted(os.listdir(d))
        print(os.path.basename(d), [(f, os.path.getsize(f"{d}/{f}")) for f in files])

    print("\n-- 小消息队列（t3.small）的目录：")
    for d in glob.glob(f"{VH}/queues/*"):
        if open(f"{d}/.queue_name").read().strip().endswith("t3.small"):
            print(sorted((f, os.path.getsize(f"{d}/{f}")) for f in os.listdir(d)))

elif sys.argv[1] == "tq":
    print("-- 声明一个非持久、非独占的 classic 队列（单独一条连接）：")
    try:
        ch.queue_declare("t3.tq", durable=False)
        print("声明成功")
    except (ChannelClosedByBroker, ConnectionClosedByBroker) as e:
        print(type(e).__name__, e.reply_code, e.reply_text.split(".")[0])
    sys.exit(0)

elif sys.argv[1] == "lat":
    ch.confirm_delivery()
    print("-- 逐条发布并等待 confirm 的平均延迟（各 200 条，1KB，空闲的持久队列）：")
    ch.queue_declare("t3.lat", durable=True)
    for name, props in [("持久消息", P), ("临时消息", T)]:
        t0 = time.perf_counter()
        for _ in range(200): ch.basic_publish("", "t3.lat", b"z" * 1024, props)
        print(f"{name}: 平均 {(time.perf_counter()-t0)/200*1000:.2f} ms/条")
    ch.queue_purge("t3.lat")
    print("\n-- 重启前的队列：")
    queues()

elif sys.argv[1] == "after":
    print("-- kill -9 并重启之后的队列：")
    queues()
    sizes("重启后")
    for q in ["t3.large", "t3.fan1", "t3.fan2", "t3.fan3"]:
        ch.queue_purge(q)
    for i in range(4):
        time.sleep(5); sizes(f"清空大消息后 {5*(i+1)} 秒")
conn.close()
