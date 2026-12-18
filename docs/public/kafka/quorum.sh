#!/bin/bash
# 速览 14：3 个控制器（node 101～103，端口 9301～9303）+ 1 个 broker（node 11，端口 9311），Kafka 4.4.0
# 用法：quorum.sh start | stop | status | killc N（kill -9 控制器 10N）| startc N
K=${K:-/opt/kx/kafka_2.13-4.4.0}; D=/opt/kdata/quorum
export KAFKA_HEAP_OPTS="-Xms256m -Xmx256m"; unset JMX_PORT
VOTERS=localhost:9301,localhost:9302,localhost:9303
cfgc() { cat <<E
process.roles=controller
node.id=10$1
controller.quorum.bootstrap.servers=$VOTERS
listeners=CONTROLLER://localhost:930$1
controller.listener.names=CONTROLLER
log.dirs=$D/c$1
E
}
cfgb() { cat <<E
process.roles=broker
node.id=11
controller.quorum.bootstrap.servers=$VOTERS
controller.listener.names=CONTROLLER
listeners=PLAINTEXT://localhost:9311
listener.security.protocol.map=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT
log.dirs=$D/b11
offsets.topic.replication.factor=1
transaction.state.log.replication.factor=1
transaction.state.log.min.isr=1
share.coordinator.state.topic.replication.factor=1
share.coordinator.state.topic.min.isr=1
E
}
case "$1" in
start)
  mkdir -p $D; for n in 1 2 3; do cfgc $n > $D/c$n.properties; done; cfgb > $D/b11.properties
  if [ ! -f $D/c1/meta.properties ]; then
    ID=$($K/bin/kafka-storage.sh random-uuid); IC=""
    for n in 1 2 3; do U[$n]=$($K/bin/kafka-storage.sh random-uuid); IC="$IC,10$n@localhost:930$n:${U[$n]}"; done
    IC=${IC#,}
    # 三个初始投票者一起格式化：每个控制器要知道全部投票者和各自的目录 ID
    for n in 1 2 3; do $K/bin/kafka-storage.sh format -t $ID -c $D/c$n.properties --initial-controllers "$IC"; done
    $K/bin/kafka-storage.sh format -t $ID -c $D/b11.properties --no-initial-controllers
  fi
  for n in 1 2 3; do $K/bin/kafka-server-start.sh -daemon $D/c$n.properties; done; sleep 5
  $K/bin/kafka-server-start.sh -daemon $D/b11.properties
  for i in $(seq 1 60); do $K/bin/kafka-broker-api-versions.sh --bootstrap-server localhost:9311 >/dev/null 2>&1 && break; sleep 1; done
  echo "就绪：broker=localhost:9311，控制器=$VOTERS";;
stop) pkill -f "$D/b11"; sleep 3; pkill -f "$D/c"; sleep 2;;
status) for n in 1 2 3; do pgrep -f "$D/c$n.properties" >/dev/null && echo "控制器 10$n 运行中" || echo "控制器 10$n 未运行"; done
  pgrep -f "$D/b11.properties" >/dev/null && echo "broker 11 运行中" || echo "broker 11 未运行";;
killc) pkill -9 -f "$D/c$2.properties"; echo "已 kill -9 控制器 10$2";;
startc) $K/bin/kafka-server-start.sh -daemon $D/c$2.properties; echo "已启动控制器 10$2";;
esac
