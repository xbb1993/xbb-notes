"""速览 15 实验：guest 只能本机登录、权限三元组、policy / x-arguments / operator policy 谁生效、policy 不能改队列类型、
vhost 限额、definitions 导出里有没有消息。
RabbitMQ 4.4.1 + pika 1.5，单节点。名称与数据均为虚构。会创建并删除用户 t15-app、vhost t15、以 t15. 开头的队列和策略。
密码在脚本里随机生成、不打印。
用法：python3 t15.py guest|perm|policy|qtype|limits|defs
本地复现：RMQCTL="docker exec rmq rabbitmqctl"；guest 实验需要一个"不是 127.0.0.1"的本机地址，用环境变量 RMQ_REMOTE_HOST 指定
（Docker 下可以用宿主机的局域网 IP，或在另一个容器里跑）。"""
import json, os, secrets, shlex, subprocess, sys, time, warnings
warnings.filterwarnings("ignore", category=DeprecationWarning)
import pika

SB = "/tmp/rmq/rabbitmq_server-4.4.1/sbin/"
CTL = shlex.split(os.environ.get("RMQCTL", SB + "rabbitmqctl"))
REMOTE = os.environ.get("RMQ_REMOTE_HOST") or subprocess.run(["hostname", "-I"], capture_output=True, text=True).stdout.split()[0]


def ctl(*args):
    r = subprocess.run([*CTL, "-q", *args], capture_output=True, text=True)
    return (r.stdout + r.stderr).rstrip()


def conn(host="localhost", user="guest", pw="guest", vhost="/"):
    return pika.BlockingConnection(pika.ConnectionParameters(host, virtual_host=vhost,
                                   credentials=pika.PlainCredentials(user, pw), connection_attempts=1))


def try_conn(label, **kw):
    try:
        c = conn(**kw)
        print(f"{label}：连接成功")
        c.close()
    except Exception as e:
        print(f"{label}：失败 → {type(e).__name__}: {str(e)[:120]}")


def guest():
    """guest 只能从本机（loopback）登录；新建的普通用户可以从别的地址登录。"""
    try_conn("guest 从 127.0.0.1 登录", host="127.0.0.1")
    try_conn(f"guest 从本机另一个地址（非 loopback）登录", host=REMOTE)
    pw = secrets.token_urlsafe(16)
    ctl("add_user", "t15-app", pw)
    ctl("set_permissions", "-p", "/", "t15-app", ".*", ".*", ".*")
    try_conn("新用户 t15-app 从同一个非 loopback 地址登录", host=REMOTE, user="t15-app", pw=pw)
    print("loopback_users =", ctl("eval", "application:get_env(rabbit, loopback_users)."))
    ctl("delete_user", "t15-app")


def perm():
    """权限是三个正则：configure（声明 / 删除）、write（发布到交换机）、read（从队列消费、绑定时读交换机）。"""
    pw = secrets.token_urlsafe(16)
    ctl("add_user", "t15-app", pw)
    # 只能发布到默认交换机（名字是空串）和读 meter. 开头的队列，不能声明任何东西
    ctl("set_permissions", "-p", "/", "t15-app", "^$", "^(amq\\.default)?$", "^meter\\.")
    c = conn()
    c.channel().queue_declare("meter.readings", durable=True, arguments={"x-queue-type": "quorum"})
    c.close()
    print("权限：", ctl("list_user_permissions", "t15-app"))
    for label, action in [
        ("声明队列 meter.new", lambda ch: ch.queue_declare("meter.new", durable=True)),
        ("发布到默认交换机（routing key = meter.readings）", lambda ch: ch.basic_publish("", "meter.readings", b"{}")),
        ("从 meter.readings 取一条", lambda ch: print("    取到：", ch.basic_get("meter.readings", auto_ack=True)[2])),
        ("从 other.q 取一条（被动声明后读）", lambda ch: ch.basic_get("other.q", auto_ack=True)),
    ]:
        c = conn(user="t15-app", pw=pw)
        ch = c.channel()
        ch.confirm_delivery()
        try:
            action(ch)
            print(f"{label}：成功")
        except Exception as e:
            print(f"{label}：失败 → {type(e).__name__}: {str(e)[:150]}")
        try:
            c.close()
        except Exception:
            pass
    ctl("delete_user", "t15-app")
    c = conn()
    c.channel().queue_delete("meter.readings")
    c.close()


def fill_and_count(q, n=12):
    c = conn()
    ch = c.channel()
    ch.confirm_delivery()
    for i in range(n):
        ch.basic_publish("", q, json.dumps({"seq": i + 1}))
    time.sleep(1)
    left = ch.queue_declare(q, passive=True).method.message_count
    c.close()
    return left


def policy():
    """同一个队列上：客户端参数 x-max-length = 10、用户 policy max-length = 5、operator policy max-length = 3，哪个生效？"""
    c = conn()
    ch = c.channel()
    for q, args in [("t15.args", {"x-queue-type": "quorum", "x-max-length": 10}), ("t15.noargs", {"x-queue-type": "quorum"})]:
        ch.queue_delete(q)
        ch.queue_declare(q, durable=True, arguments=args)
    c.close()
    print("① 只有客户端参数 x-max-length=10：t15.args 发 12 条后剩", fill_and_count("t15.args"))
    ctl("set_policy", "t15-len", "^t15\\.", '{"max-length": 5}', "--apply-to", "queues", "--priority", "1")
    time.sleep(1)
    for q in ("t15.args", "t15.noargs"):
        ctl("purge_queue", q)
    print("② 再加用户 policy max-length=5：t15.args（有参数 10）剩", fill_and_count("t15.args"),
          "；t15.noargs（无参数）剩", fill_and_count("t15.noargs"))
    ctl("set_operator_policy", "t15-op", "^t15\\.", '{"max-length": 3}', "--apply-to", "queues")
    time.sleep(1)
    for q in ("t15.args", "t15.noargs"):
        ctl("purge_queue", q)
    print("③ 再加 operator policy max-length=3：t15.args 剩", fill_and_count("t15.args"),
          "；t15.noargs 剩", fill_and_count("t15.noargs"))
    print(ctl("list_queues", "name", "policy", "operator_policy", "effective_policy_definition"))
    ctl("set_operator_policy", "t15-op", "^t15\\.", '{"max-length": 100}', "--apply-to", "queues")
    time.sleep(1)
    for q in ("t15.args", "t15.noargs"):
        ctl("purge_queue", q)
    print("④ 把 operator policy 改成 100（比用户 policy 的 5 大）：t15.noargs 剩", fill_and_count("t15.noargs"),
          "；t15.args 剩", fill_and_count("t15.args"))
    print(ctl("list_queues", "name", "effective_policy_definition"))
    ctl("clear_policy", "t15-len")
    ctl("clear_operator_policy", "t15-op")
    c = conn()
    for q in ("t15.args", "t15.noargs"):
        c.channel().queue_delete(q)
    c.close()


def qtype():
    """policy 里写 queue-type 能不能把 classic 队列变成 quorum？"""
    print("设置含 queue-type 的 policy：", ctl("set_policy", "t15-type", "^t15\\.", '{"queue-type": "quorum"}', "--apply-to", "queues"))
    c = conn()
    ch = c.channel()
    ch.queue_delete("t15.typed")
    ch.queue_declare("t15.typed", durable=True)
    c.close()
    print(ctl("list_queues", "name", "type", "policy"))
    ctl("clear_policy", "t15-type")
    c = conn()
    c.channel().queue_delete("t15.typed")
    c.close()


def limits():
    """vhost 限额：最多 2 个队列。"""
    ctl("add_vhost", "t15")
    ctl("set_permissions", "-p", "t15", "guest", ".*", ".*", ".*")
    ctl("set_vhost_limits", "-p", "t15", '{"max-queues": 2}')
    print("限额：", ctl("list_vhost_limits", "-p", "t15"))
    c = conn(vhost="t15")
    for i in range(1, 4):
        try:
            c.channel().queue_declare(f"t15.q{i}", durable=True)
            print(f"声明第 {i} 个队列：成功")
        except Exception as e:
            print(f"声明第 {i} 个队列：失败 → {type(e).__name__}: {str(e)[:150]}")
            break
    try:
        c.close()
    except Exception:
        pass
    ctl("delete_vhost", "t15")


def defs():
    """definitions 导出的是拓扑和配置，不含消息。"""
    c = conn()
    ch = c.channel()
    ch.queue_delete("t15.defs")
    ch.queue_declare("t15.defs", durable=True, arguments={"x-queue-type": "quorum"})
    ch.confirm_delivery()
    for i in range(3):
        ch.basic_publish("", "t15.defs", json.dumps({"meter": "m1", "seq": i}))
    c.close()
    path = "/tmp/t15-defs.json"
    print(ctl("export_definitions", path))
    d = json.load(open(path))
    print("顶层键：", sorted(d.keys()))
    q = [x for x in d["queues"] if x["name"] == "t15.defs"][0]
    print("t15.defs 在文件里的样子：", json.dumps(q, ensure_ascii=False))
    print("文件里有没有消息内容（搜 \"seq\"）：", '"seq"' in open(path).read())
    print("用户条目里的字段：", sorted(d["users"][0].keys()))
    c = conn()
    c.channel().queue_delete("t15.defs")
    c.close()


if __name__ == "__main__":
    modes = {"guest": guest, "perm": perm, "policy": policy, "qtype": qtype, "limits": limits, "defs": defs}
    if len(sys.argv) != 2 or sys.argv[1] not in modes:
        sys.exit("用法：python3 t15.py " + "|".join(modes))
    modes[sys.argv[1]]()
