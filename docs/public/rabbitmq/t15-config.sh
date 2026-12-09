#!/usr/bin/env bash
# 速览 15 实验：rabbitmq.conf 与 advanced.config 写同一个键时谁生效；运行时命令改的值重启后还在不在。
# 适用于云端解压包（generic-unix）。会在 $RABBITMQ_HOME/etc/rabbitmq/ 下临时写两个配置文件，结束时删除并重启。
# 本地 Docker 复现：把两个文件挂进容器的 /etc/rabbitmq/，用 docker restart 代替下面的 stop / start。
set -u
export ELIXIR_ERL_OPTIONS="+fnu"
HOME_DIR=/tmp/rmq/rabbitmq_server-4.4.1
S=$HOME_DIR/sbin
ETC=$HOME_DIR/etc/rabbitmq

restart() {
  $S/rabbitmqctl -q stop >/dev/null 2>&1
  sleep 3
  $S/rabbitmq-server -detached >/dev/null 2>&1
  for i in $(seq 1 40); do $S/rabbitmqctl -q status >/dev/null 2>&1 && return; sleep 2; done
  echo "节点没起来"; exit 1
}
wm() { $S/rabbitmqctl -q eval 'vm_memory_monitor:get_vm_memory_high_watermark().' 2>/dev/null; }

echo "== ① 只有 rabbitmq.conf：vm_memory_high_watermark.relative = 0.5"
echo "vm_memory_high_watermark.relative = 0.5" > $ETC/rabbitmq.conf
restart; echo "生效值：$(wm)"

echo "== ② 再加 advanced.config：同一个键写 0.55"
echo "[{rabbit, [{vm_memory_high_watermark, {relative, 0.55}}]}]." > $ETC/advanced.config
restart; echo "生效值：$(wm)"
echo "status 里的 Config files："; $S/rabbitmq-diagnostics -q status 2>/dev/null | sed -n '/^Config files/,/^Log file/p' | grep -v "^Log file"

echo "== ③ 运行时命令改成 0.4（不写文件），再重启"
$S/rabbitmqctl -q set_vm_memory_high_watermark 0.4 >/dev/null 2>&1; echo "改完：$(wm)"
restart; echo "重启后：$(wm)"

echo "== 清理：删掉两个配置文件并重启"
rm -f $ETC/rabbitmq.conf $ETC/advanced.config
restart; echo "恢复默认：$(wm)"
