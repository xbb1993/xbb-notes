#!/usr/bin/env bash
# 单机起 3 个 RabbitMQ 节点 r1@vm / r2@vm / r3@vm 组成集群（AMQP 端口 5681 / 5682 / 5683）。
# 主机名必须是 vm（Docker 里用 --hostname vm）。RMQ_SBIN 指向 RabbitMQ 的 sbin 目录（官方镜像是 /opt/rabbitmq/sbin）。
# 每个节点用自己的空配置目录（RABBITMQ_CONFIG_FILES），不读系统里已有的配置文件，避免 3 个节点抢同一个端口。
# 用法：cluster.sh form | start N | stop N | kill N | pause N | resume N | ctl N 参数… | queues N 参数… | diag N 参数… | upgrade N 参数…
SB=${RMQ_SBIN:-/tmp/rmq/rabbitmq_server-4.4.1/sbin}
export ELIXIR_ERL_OPTIONS="+fnu"
envof() { local n=$1; local b=/tmp/rmqc/n$n; mkdir -p $b/mnesia $b/log $b/conf.d; [ -f $b/enabled_plugins ] || echo "[]." > $b/enabled_plugins
  echo "RABBITMQ_NODENAME=r$n@vm RABBITMQ_NODE_PORT=$((5680+n)) RABBITMQ_DIST_PORT=$((25680+n)) RABBITMQ_MNESIA_BASE=$b/mnesia RABBITMQ_LOG_BASE=$b/log RABBITMQ_ENABLED_PLUGINS_FILE=$b/enabled_plugins RABBITMQ_PID_FILE=$b/pid RABBITMQ_CONFIG_FILES=$b/conf.d"; }
ctl() { local n=$1; shift; env $(envof $n) $SB/rabbitmqctl -n r$n@vm "$@"; }
case "$1" in
  start) env $(envof $2) $SB/rabbitmq-server -detached >/dev/null 2>&1
         for i in $(seq 1 60); do ctl $2 -q status >/dev/null 2>&1 && break; sleep 1; done; echo "r$2@vm up" ;;
  stop)  ctl $2 -q stop ;;
  kill)  kill -9 $(cat /tmp/rmqc/n$2/pid) && echo "r$2@vm killed" ;;
  pause) kill -STOP $(cat /tmp/rmqc/n$2/pid) && echo "r$2@vm paused" ;;
  resume) kill -CONT $(cat /tmp/rmqc/n$2/pid) && echo "r$2@vm resumed" ;;
  ctl)   n=$2; shift 2; ctl $n "$@" ;;
  queues) n=$2; shift 2; env $(envof $n) $SB/rabbitmq-queues -n r$n@vm "$@" ;;
  diag)  n=$2; shift 2; env $(envof $n) $SB/rabbitmq-diagnostics -n r$n@vm "$@" ;;
  upgrade) n=$2; shift 2; env $(envof $n) $SB/rabbitmq-upgrade -n r$n@vm "$@" ;;
  form)  for n in 1 2 3; do $0 start $n; done
         for n in 2 3; do ctl $n -q stop_app; ctl $n -q join_cluster r1@vm; ctl $n -q start_app; done
         ctl 1 -q cluster_status | head -20 ;;
esac
