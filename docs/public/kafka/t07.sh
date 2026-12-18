#!/bin/bash
# 专题 7 实验（Kafka 4.4.0 单节点）
K=${K:-/opt/kx/kafka_2.13-4.4.0}
mkdir -p cls && javac -proc:none -encoding UTF-8 -cp "$K/libs/*" -d cls RebalanceExp.java
run() {  # run 标签 总秒数 每条毫秒 [消费者参数...]：持续写入 6 分区主题，第 15 秒加入 C
  L=$1; TOTAL=$2; WORK=$3; shift 3
  T=t7rb$(date +%s); G=g$T
  $K/bin/kafka-topics.sh --bootstrap-server localhost:9092 --create --topic $T --partitions 6 >/dev/null
  $K/bin/kafka-producer-perf-test.sh --topic $T --num-records $((3000*TOTAL+15000)) --record-size 100 --throughput 3000 \
    --producer-props bootstrap.servers=localhost:9092 >/dev/null &
  sleep 2; echo "== $L"
  java -Dstdout.encoding=UTF-8 -Dwork=$WORK -cp "cls:$K/libs/*" RebalanceExp $T $G $TOTAL 15 "$@"
  wait
}
run "急切式" 45 5 partition.assignment.strategy=org.apache.kafka.clients.consumer.RangeAssignor max.poll.records=500
run "协作式" 45 5 partition.assignment.strategy=org.apache.kafka.clients.consumer.CooperativeStickyAssignor max.poll.records=500
run "新协议" 45 5 group.protocol=consumer max.poll.records=500
# 每批处理超过 max.poll.interval.ms：反复再均衡、位移提交不上去
T=t7slow$(date +%s); G=g$T
$K/bin/kafka-topics.sh --bootstrap-server localhost:9092 --create --topic $T --partitions 2
seq 1 20000 | $K/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic $T
java -Dstdout.encoding=UTF-8 -Dwork=25 -cp "cls:$K/libs/*" RebalanceExp $T $G 60 59 \
  max.poll.interval.ms=10000 max.poll.records=500 auto.offset.reset=earliest
$K/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --describe --group $G
