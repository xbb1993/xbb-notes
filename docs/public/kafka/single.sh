#!/bin/bash
# 环境：Kafka 4.4.0 解压到 $K，Java 17+。数据目录 $D。
# 单节点 KRaft（broker + controller 合并模式），Kafka 4.4.0
# 用法：single.sh start | stop | status
K=${K:-/opt/kx/kafka_2.13-4.4.0}
D=/opt/kdata/single
CFG=/opt/kdata/single.properties
export KAFKA_HEAP_OPTS="-Xms512m -Xmx512m"
export JMX_PORT=${JMX_PORT:-9999}
# 只在本机回环上开 JMX，避免依赖主机名解析
export KAFKA_JMX_OPTS="-Dcom.sun.management.jmxremote -Dcom.sun.management.jmxremote.authenticate=false -Dcom.sun.management.jmxremote.ssl=false -Dcom.sun.management.jmxremote.host=127.0.0.1 -Djava.rmi.server.hostname=127.0.0.1"
EXTRA="${EXTRA:-}"   # 追加到配置末尾的参数，如 EXTRA="num.io.threads=1"
case "$1" in
start)
  mkdir -p $D
  sed "s#^log.dirs=.*#log.dirs=$D#" $K/config/server.properties > $CFG
  for kv in $EXTRA; do echo "$kv" >> $CFG; done
  if [ ! -f $D/meta.properties ]; then
    ID=$($K/bin/kafka-storage.sh random-uuid)
    $K/bin/kafka-storage.sh format --standalone -t $ID -c $CFG
  fi
  $K/bin/kafka-server-start.sh -daemon $CFG
  for i in $(seq 1 40); do
    $K/bin/kafka-broker-api-versions.sh --bootstrap-server localhost:9092 >/dev/null 2>&1 && { echo "已就绪"; exit 0; }
    sleep 1
  done
  echo "启动超时"; tail -20 $K/logs/server.log; exit 1;;
stop) $K/bin/kafka-server-stop.sh; sleep 3;;
status) pgrep -f 'kafka.Kafka' >/dev/null && echo 运行中 || echo 未运行;;
esac
