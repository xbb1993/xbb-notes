"""速览 16 实验：健康检查分级（耗时、退出码、告警时谁报错）、Prometheus 三个端点、管理 HTTP API 的队列字段、
rabbitmq-queues 的检查命令、Firehose 消息追踪。
RabbitMQ 4.4.1 + pika 1.5，单节点，需启用 rabbitmq_management 与 rabbitmq_prometheus。名称与数据均为虚构。
会创建并删除以 t16. 开头的队列；health 会临时把内存水位调到 50 MB，结束时恢复为 0.6；trace 会临时打开 Firehose。
管理 API 的账号从环境变量 RMQ_API_USER / RMQ_API_PASS 读取，默认用本机可登录的默认用户。
用法：python3 t16.py health|prom|api|queues|trace
本地复现：RMQCTL="docker exec rmq rabbitmqctl" RMQDIAG="docker exec rmq rabbitmq-diagnostics" RMQQUEUES="docker exec rmq rabbitmq-queues"
（容器要映射 5672、15672、15692 端口）"""
import base64, json, os, shlex, subprocess, sys, time, urllib.error, urllib.request, warnings
warnings.filterwarnings("ignore", category=DeprecationWarning)
import pika

SB = "/tmp/rmq/rabbitmq_server-4.4.1/sbin/"
CTL = shlex.split(os.environ.get("RMQCTL", SB + "rabbitmqctl"))
DIAG = shlex.split(os.environ.get("RMQDIAG", SB + "rabbitmq-diagnostics"))
QUEUES = shlex.split(os.environ.get("RMQQUEUES", SB + "rabbitmq-queues"))
API_USER = os.environ.get("RMQ_API_USER", "guest")
API_PASS = os.environ.get("RMQ_API_PASS", "guest")


def run(cmd):
    t = time.time()
    r = subprocess.run(cmd, capture_output=True, text=True)
    out = "\n".join(l for l in (r.stdout + r.stderr).splitlines() if "latin1" not in l and "ELIXIR_ERL_OPTIONS" not in l)
    return r.returncode, time.time() - t, out.strip()


def ctl(*a):
    return run([*CTL, "-q", *a])[2]


def http(url, auth=False):
    req = urllib.request.Request(url)
    if auth:
        req.add_header("Authorization", "Basic " + base64.b64encode(f"{API_USER}:{API_PASS}".encode()).decode())
    return urllib.request.urlopen(req, timeout=30).read().decode()


def conn():
    return pika.BlockingConnection(pika.ConnectionParameters("localhost"))


def prepare(q="t16.readings", ready=3, unacked=1):
    """准备一个 quorum 队列：ready 3 条、unacked 1 条（连接保持打开）。"""
    c = conn()
    ch = c.channel()
    ch.queue_delete(q)
    ch.queue_declare(q, durable=True, arguments={"x-queue-type": "quorum"})
    ch.confirm_delivery()
    for i in range(ready + unacked):
        ch.basic_publish("", q, json.dumps({"meter": "m1", "seq": i + 1}), pika.BasicProperties(delivery_mode=2))
    for _ in range(unacked):
        ch.basic_get(q, auto_ack=False)
    return c


def health():
    stages = [("阶段 1", ["ping"]), ("阶段 2", ["status"]), ("阶段 3", ["check_running"]), ("阶段 3", ["check_local_alarms"]), ("阶段 3 替代", ["check_alarms"]),
              ("阶段 4", ["check_port_connectivity"]), ("阶段 5", ["check_virtual_hosts"])]

    def all_checks(title):
        print(title)
        for st, args in stages:
            code, secs, out = run([*DIAG, "-q", *args])
            first = out.splitlines()[0][:90] if out else ""
            print(f"  {st} {args[0]:24s} 退出码 {code}  用时 {secs:4.1f} s  {first if code else ''}")
        for path in ("alarms", "local-alarms", "ready-to-serve-clients"):
            try:
                body, code = http(f"http://localhost:15672/api/health/checks/{path}", auth=True), 200
            except urllib.error.HTTPError as e:
                body, code = e.read().decode(), e.code
            print(f"  HTTP /api/health/checks/{path:22s} {code}  {body[:100]}")
    all_checks("== 正常时")
    ctl("set_vm_memory_high_watermark", "absolute", "50MB")
    time.sleep(3)
    all_checks("== 内存告警时（水位临时调到 50 MB）")
    ctl("set_vm_memory_high_watermark", "0.6")
    time.sleep(2)
    print("恢复后 alarms：", ctl("eval", "rabbit_alarm:get_alarms()."))


def prom():
    c = prepare()
    time.sleep(12)                                     # 等两个统计周期
    agg = http("http://localhost:15692/metrics")
    lines = [l for l in agg.splitlines() if l and not l.startswith("#")]
    print(f"/metrics：{len(agg) / 1024:.0f} KB，{len(lines)} 个样本")
    for name in ("rabbitmq_queue_messages_ready", "rabbitmq_queue_messages_unacked", "rabbitmq_connections ",
                 "rabbitmq_alarms_memory_used_watermark", "rabbitmq_alarms_free_disk_space_watermark",
                 "rabbitmq_process_resident_memory_bytes", "rabbitmq_resident_memory_limit_bytes", "rabbitmq_disk_space_available_bytes"):
        for l in lines:
            if l.startswith(name.strip()) and (name.endswith(" ") is False or l.split("{")[0].split(" ")[0] == name.strip()):
                print("   ", l)
                break
    print("   含 \"blocked\" 的样本：", [l.split(" ")[0] for l in lines if "blocked" in l][:5])
    po = http("http://localhost:15692/metrics/per-object")
    print(f"/metrics/per-object：{len(po) / 1024:.0f} KB")
    for l in po.splitlines():
        if l.startswith("rabbitmq_queue_messages_ready{") and "t16.readings" in l:
            print("   ", l)
    det = http("http://localhost:15692/metrics/detailed?family=queue_coarse_metrics")
    print(f"/metrics/detailed?family=queue_coarse_metrics：{len(det) / 1024:.1f} KB")
    for l in det.splitlines():
        if "t16.readings" in l:
            print("   ", l)
    print("/metrics/detailed 不带参数：", len(http("http://localhost:15692/metrics/detailed")), "字节")
    c.close()
    c = conn()
    c.channel().queue_delete("t16.readings")
    c.close()


def api():
    c = prepare()
    ch = c.channel()
    for i in range(50):
        ch.basic_publish("", "t16.readings", json.dumps({"meter": "m2", "seq": i}))
    time.sleep(12)
    q = json.loads(http("http://localhost:15672/api/queues/%2F/t16.readings", auth=True))
    keep = {k: q.get(k) for k in ("type", "messages", "messages_ready", "messages_unacknowledged", "consumers", "consumer_capacity", "state", "leader", "members")}
    print("队列字段：", json.dumps(keep, ensure_ascii=False))
    ms = q.get("message_stats", {})
    print("message_stats 里有：", sorted(k for k in ms if not k.endswith("_details")))
    print("publish 速率：", ms.get("publish_details"))
    ov = json.loads(http("http://localhost:15672/api/overview", auth=True))
    print("overview 的 queue_totals：", ov.get("queue_totals"))
    print("overview 的 object_totals：", ov.get("object_totals"))
    c.close()
    c = conn()
    c.channel().queue_delete("t16.readings")
    c.close()


def queues():
    c = prepare()
    for args in (["quorum_status", "t16.readings", "--formatter", "json"], ["check_if_node_is_quorum_critical"], ["check_if_node_is_mirror_sync_critical"]):
        code, secs, out = run([*QUEUES, "-q", *args])
        print(f"rabbitmq-queues {' '.join(args)}：退出码 {code}")
        print("   " + "\n   ".join(out.splitlines()[:8]))
    c.close()
    c = conn()
    c.channel().queue_delete("t16.readings")
    c.close()


def trace():
    """Firehose：打开后，每条发布和投递都复制一份发到 amq.rabbitmq.trace。"""
    print(ctl("trace_on"))
    c = conn()
    ch = c.channel()
    ch.queue_delete("t16.readings")
    ch.queue_declare("t16.readings", durable=True)
    ch.queue_declare("t16.trace", exclusive=True)
    ch.queue_bind("t16.trace", "amq.rabbitmq.trace", "#")
    ch.basic_publish("", "t16.readings", json.dumps({"meter": "m1", "seq": 1}))
    ch.basic_get("t16.readings", auto_ack=True)
    time.sleep(1)
    while True:
        m, props, body = ch.basic_get("t16.trace", auto_ack=True)
        if not m:
            break
        h = props.headers or {}
        print(f"追踪消息 routing key = {m.routing_key}；头：exchange_name={h.get('exchange_name')!r} routing_keys={h.get('routing_keys')} "
              f"user={h.get('user')} routed_queues={h.get('routed_queues')}；消息体 = {body.decode()}")
    print(ctl("trace_off"))
    ch.queue_delete("t16.readings")
    c.close()


if __name__ == "__main__":
    modes = {"health": health, "prom": prom, "api": api, "queues": queues, "trace": trace}
    if len(sys.argv) != 2 or sys.argv[1] not in modes:
        sys.exit("用法：python3 t16.py " + "|".join(modes))
    modes[sys.argv[1]]()
