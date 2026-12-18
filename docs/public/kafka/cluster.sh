#!/bin/bash
# 单机集群：1 个独立控制器（node 100，端口 9193）+ 3 个 broker（node 1～3，端口 9201～9203），Kafka 4.4.0
# 用法：cluster.sh start | stop | status | kill N（kill -9 第 N 个 broker）| startb N（单独启动第 N 个 broker）
K=${K:-/opt/kx/kafka_2.13-4.4.0}
D=/opt/kdata/cluster
export KAFKA_HEAP_OPTS="-Xms384m -Xmx384m"
unset JMX_PORT
cfg_controller() {
  cat <<EOF
process.roles=controller
node.id=100
controller.quorum.bootstrap.servers=localhost:9193
listeners=CONTROLLER://localhost:9193
controller.listener.names=CONTROLLER
log.dirs=$D/c100
EOF
}
cfg_broker() {  # $1 = 1..3
  cat <<EOF
process.roles=broker
node.id=$1
broker.rack=rack$1
controller.quorum.bootstrap.servers=localhost:9193
controller.listener.names=CONTROLLER
listeners=PLAINTEXT://localhost:920$1
advertised.listeners=PLAINTEXT://localhost:920$1
listener.security.protocol.map=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT
log.dirs=$D/b$1
num.partitions=1
default.replication.factor=3
offsets.topic.replication.factor=3
transaction.state.log.replication.factor=3
transaction.state.log.min.isr=2
share.coordinator.state.topic.replication.factor=3
share.coordinator.state.topic.min.isr=2
EOF
}
startb() {
  $K/bin/kafka-server-start.sh -daemon $D/b$1.properties
}
waitb() {  # 等待 broker $1 可用
  for i in $(seq 1 60); do
    $K/bin/kafka-broker-api-versions.sh --bootstrap-server localhost:920$1 >/dev/null 2>&1 && return 0; sleep 1
  done; echo "broker $1 启动超时"; return 1
}
case "$1" in
start)
  mkdir -p $D
  cfg_controller > $D/c100.properties
  for n in 1 2 3; do cfg_broker $n > $D/b$n.properties; done
  if [ ! -f $D/c100/meta.properties ]; then
    ID=$($K/bin/kafka-storage.sh random-uuid)
    $K/bin/kafka-storage.sh format --standalone -t $ID -c $D/c100.properties
    for n in 1 2 3; do $K/bin/kafka-storage.sh format -t $ID -c $D/b$n.properties; done
  fi
  $K/bin/kafka-server-start.sh -daemon $D/c100.properties; sleep 4
  for n in 1 2 3; do startb $n; done
  for n in 1 2 3; do waitb $n || exit 1; done
  echo "集群已就绪：bootstrap=localhost:9201,localhost:9202,localhost:9203";;
stop)
  pkill -f "$D/b" ; sleep 4; pkill -f "$D/c100"; sleep 2;;
status)
  for n in 1 2 3; do pgrep -f "$D/b$n.properties" >/dev/null && echo "broker $n 运行中" || echo "broker $n 未运行"; done
  pgrep -f "$D/c100.properties" >/dev/null && echo "控制器运行中" || echo "控制器未运行";;
kill) pkill -9 -f "$D/b$2.properties"; echo "已 kill -9 broker $2";;
startb) startb $2; waitb $2 && echo "broker $2 已就绪";;
esac
