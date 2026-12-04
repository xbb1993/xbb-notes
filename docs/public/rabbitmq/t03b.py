"""专题 3 补充实验（RabbitMQ 4.4.1 + pika 1.5）。名称与数据均为虚构。
用法：
  python3 t03b.py sync      # classic / quorum 队列回 confirm 前有没有 fsync：用 strace 统计 broker 进程的系统调用
                            # （需要在 broker 所在的 Linux 主机上有 strace 和 ptrace 权限）
  python3 t03b.py fanout    # 小消息、大消息 fanout 进 3 个队列各存几份（需要能读节点数据目录 RMQDATA）
  python3 t03b.py buffer    # 开 / 不开 confirm 时，消息什么时候真正写进 .qi / .qs（需要 RMQDATA）
  python3 t03b.py crash     # 写缓冲里的消息遇到 kill -9；按云端解压版重启 broker（RMQSBIN），本地 Docker 需自行改写
  python3 t03b.py graceful  # 写缓冲里的消息遇到正常停止（rabbitmqctl stop）；同上
"""
import json, os, shlex, subprocess, sys, time, warnings, glob
warnings.filterwarnings("ignore", category=DeprecationWarning)
import pika

CTL = shlex.split(os.environ.get("RMQCTL", "/tmp/rmq/rabbitmq_server-4.4.1/sbin/rabbitmqctl"))
DATA = os.environ.get("RMQDATA", "/tmp/rmq/rabbitmq_server-4.4.1/var/lib/rabbitmq/mnesia/rabbit@vm")
PARAMS = pika.ConnectionParameters("localhost")


def publish(qname, n, size, qtype="classic", fanout_to=None):
    conn = pika.BlockingConnection(PARAMS)
    ch = conn.channel()
    targets = fanout_to or [qname]
    for q in targets:
        ch.queue_delete(q)
        ch.queue_declare(q, durable=True, arguments={"x-queue-type": qtype})
    exchange = ""
    if fanout_to:
        ch.exchange_delete("t3b.fan")
        ch.exchange_declare("t3b.fan", "fanout", durable=True)
        for q in fanout_to:
            ch.queue_bind(q, "t3b.fan")
        exchange = "t3b.fan"
    ch.confirm_delivery()
    body = json.dumps({"meter": "m1", "pad": "x" * size})
    for i in range(n):
        ch.basic_publish(exchange, qname if not fanout_to else "", body, pika.BasicProperties(delivery_mode=2))
    conn.close()


def sync():
    pid = subprocess.run(["pgrep", "-f", "beam.smp.*rabbit"], capture_output=True, text=True).stdout.split()[0]
    for qtype, size in (("classic", 200), ("classic", 8000), ("quorum", 200)):
        log = f"/tmp/t3b-strace-{qtype}-{size}.txt"
        st = subprocess.Popen(["strace", "-f", "-y", "-p", pid, "-e", "trace=fsync,fdatasync,write,writev,pwrite64,pwritev",
                               "-o", log], stderr=subprocess.DEVNULL)
        time.sleep(2)
        publish(f"t3b.sync.{qtype}", 200, size, qtype)       # 逐条发布，每条等 confirm
        time.sleep(1)
        st.terminate(); st.wait()
        text = open(log).read()
        count = lambda name: sum(1 for line in text.splitlines() if f" {name}(" in line or line.startswith(f"{name}("))
        print(f"{qtype:>7} 队列，200 条 {size} B 持久消息逐条等 confirm：fsync {count('fsync')} 次，"
              f"fdatasync {count('fdatasync')} 次")
        files = {}
        for line in text.splitlines():
            for name in ("fsync(", "fdatasync(", "pwrite64(", "pwritev(", "writev(", "write("):
                if (name in line and "<" in line and not (name == "write(" and ("pwrite" in line or "writev" in line))
                        and (name not in ("write(", "writev(") or "msg_store" in line)):
                    path = line.split("<", 1)[1].split(">", 1)[0]
                    key = (name.rstrip("("), "/".join(path.split("/")[-3:]))
                    files[key] = files.get(key, 0) + 1
        for (name, path), n in sorted(files.items(), key=lambda kv: -kv[1])[:6]:
            print(f"    {name:<9} {n:>4} 次  …/{path}")


def dir_size(pattern):
    return sum(os.path.getsize(f) for p in glob.glob(pattern, recursive=True) for f in ([p] if os.path.isfile(p) else []))


def fanout():
    vhost = glob.glob(f"{DATA}/msg_stores/vhosts/*")[0]
    for size in (200, 8000):
        qs = [f"t3b.fan{i}" for i in (1, 2, 3)]
        before_q = dir_size(f"{vhost}/queues/**/*.qs")
        before_s = dir_size(f"{vhost}/msg_store_persistent/*")
        publish("", 1000, size, fanout_to=qs)
        time.sleep(1)
        after_q = dir_size(f"{vhost}/queues/**/*.qs")
        after_s = dir_size(f"{vhost}/msg_store_persistent/*")
        print(f"1000 条 {size} B 持久消息经 fanout 进 3 个队列：各队列 .qs 合计 +{(after_q - before_q) / 1e6:.2f} MB，"
              f"共享存储 +{(after_s - before_s) / 1e6:.2f} MB（消息体合计 {1000 * size / 1e6:.2f} MB）")
        conn = pika.BlockingConnection(PARAMS)
        ch = conn.channel()
        for q in qs:
            ch.queue_delete(q)
        conn.close()
        time.sleep(1)


if __name__ == "__main__" and sys.argv[1] in ("sync", "fanout"):
    {"sync": sync, "fanout": fanout}[sys.argv[1]]()


SBIN = os.environ.get("RMQSBIN", "/tmp/rmq/rabbitmq_server-4.4.1/sbin")


def queue_dir(name):
    for f in glob.glob(f"{DATA}/msg_stores/vhosts/*/queues/*/.queue_name"):
        if open(f, "rb").read().decode(errors="ignore").find(f"QUEUE: {name}") >= 0:
            return os.path.dirname(f)


def files_size(d):
    return {ext: sum(os.path.getsize(p) for p in glob.glob(f"{d}/*{ext}")) for ext in (".qi", ".qs")}


def restart_broker(kill=True):
    pid = subprocess.run(["pgrep", "-f", "beam.smp.*rabbit"], capture_output=True, text=True).stdout.split()[0]
    os.kill(int(pid), 9)
    time.sleep(1)
    subprocess.run([f"{SBIN}/rabbitmq-server", "-detached"], env={**os.environ, "ELIXIR_ERL_OPTIONS": "+fnu"},
                   capture_output=True)
    for _ in range(60):
        if subprocess.run([*CTL, "-q", "status"], capture_output=True).returncode == 0:
            break
        time.sleep(1)
    time.sleep(2)


def count(name):
    for line in subprocess.run([*CTL, "-q", "list_queues", "name", "messages"], capture_output=True,
                               text=True).stdout.splitlines():
        if line.split("\t")[0] == name:
            return line.split("\t")[1]


def buffer():
    name = "t3b.buf"
    body = json.dumps({"meter": "m1", "pad": "x" * 200})
    for confirm in (False, True):
        conn = pika.BlockingConnection(PARAMS)
        ch = conn.channel()
        ch.queue_delete(name)
        ch.queue_declare(name, durable=True)
        if confirm:
            ch.confirm_delivery()
        time.sleep(0.5)
        d = queue_dir(name)
        t0 = time.perf_counter()
        for i in range(50):
            ch.basic_publish("", name, body, pika.BasicProperties(delivery_mode=2))
        conn.process_data_events(0)
        sizes = []
        for wait in (0.05, 0.3, 1, 3, 10):
            time.sleep(max(0, wait - (time.perf_counter() - t0)))
            s = files_size(d)
            sizes.append(f"{wait}s: .qi {s['.qi']} B / .qs {s['.qs']} B")
        print(("开 confirm（每条等 ack）" if confirm else "不开 confirm") + "，发 50 条 200 B 持久消息后，队列目录里的文件大小：")
        for s in sizes:
            print("   ", s)
        conn.close()


def crash():
    name = "t3b.crash"
    body = json.dumps({"meter": "m1", "pad": "x" * 200})
    for confirm, wait in ((False, 0.05), (False, 3), (True, 0.05)):
        conn = pika.BlockingConnection(PARAMS)
        ch = conn.channel()
        ch.queue_delete(name)
        ch.queue_declare(name, durable=True)
        if confirm:
            ch.confirm_delivery()                          # 每条都等到 ack
        time.sleep(0.5)
        for i in range(50):
            ch.basic_publish("", name, body, pika.BasicProperties(delivery_mode=2))
        conn.process_data_events(0)
        time.sleep(wait)
        mode = "开 confirm、50 条都收到 ack" if confirm else "不开 confirm 发 50 条持久消息"
        print(f"{mode}，{wait}s 后 kill -9 broker；kill 前队列显示 {count(name)} 条")
        restart_broker()
        print(f"    重启后队列里剩 {count(name)} 条")


if __name__ == "__main__" and sys.argv[1] in ("buffer", "crash"):
    {"buffer": buffer, "crash": crash}[sys.argv[1]]()


def graceful():
    name = "t3b.stop"
    body = json.dumps({"meter": "m1", "pad": "x" * 200})
    conn = pika.BlockingConnection(PARAMS)
    ch = conn.channel()
    ch.queue_delete(name)
    ch.queue_declare(name, durable=True)
    time.sleep(0.5)
    for i in range(50):
        ch.basic_publish("", name, body, pika.BasicProperties(delivery_mode=2))   # 不开 confirm
    conn.process_data_events(0)
    time.sleep(0.05)
    print(f"不开 confirm 发 50 条持久消息，0.05s 后正常停止 broker（rabbitmqctl stop）；停止前队列显示 {count(name)} 条")
    subprocess.run([*CTL, "-q", "stop"], capture_output=True)
    time.sleep(2)
    subprocess.run([f"{SBIN}/rabbitmq-server", "-detached"], env={**os.environ, "ELIXIR_ERL_OPTIONS": "+fnu"},
                   capture_output=True)
    for _ in range(60):
        if subprocess.run([*CTL, "-q", "status"], capture_output=True).returncode == 0:
            break
        time.sleep(1)
    time.sleep(2)
    print(f"    重启后队列里剩 {count(name)} 条")


if __name__ == "__main__" and sys.argv[1] == "graceful":
    graceful()
