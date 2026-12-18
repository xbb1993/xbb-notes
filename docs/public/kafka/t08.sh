#!/bin/bash
# 专题 8 实验
K=${K:-/opt/kx/kafka_2.13-4.4.0}
mkdir -p cls && javac -proc:none -encoding UTF-8 -cp "$K/libs/*" -d cls KeyMoveExp.java
# 1) 加分区后 key 换分区的比例（生产者内置分区函数）
java -Dstdout.encoding=UTF-8 -cp "cls:$K/libs/*" KeyMoveExp 100000 "6->7" "6->8" "6->12" "12->24"
# 2) 真实主题上验证（单节点，先 ./single.sh start）
T=t8add$(date +%s); SEP=$'\t'
$K/bin/kafka-topics.sh --bootstrap-server localhost:9092 --create --topic $T --partitions 6
printf 'm1\tbefore\n' | $K/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic $T --reader-property parse.key=true --reader-property key.separator="$SEP"
$K/bin/kafka-get-offsets.sh --bootstrap-server localhost:9092 --topic $T
$K/bin/kafka-topics.sh --bootstrap-server localhost:9092 --alter --topic $T --partitions 8; sleep 2
printf 'm1\tafter\n' | $K/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic $T --reader-property parse.key=true --reader-property key.separator="$SEP"
$K/bin/kafka-get-offsets.sh --bootstrap-server localhost:9092 --topic $T
$K/bin/kafka-topics.sh --bootstrap-server localhost:9092 --alter --topic $T --partitions 4   # 报错：不能减少
# 3) 分区重分配与限流（先 ./single.sh stop; ./cluster.sh start）
B=localhost:9201
$K/bin/kafka-topics.sh --bootstrap-server $B --create --topic t8r --replica-assignment 1,2,1,2,1,2
$K/bin/kafka-producer-perf-test.sh --topic t8r --num-records 1000000 --record-size 200 --throughput -1 --producer-props bootstrap.servers=$B acks=1
$K/bin/kafka-topics.sh --bootstrap-server $B --describe --topic t8r
echo '{"version":1,"partitions":[{"topic":"t8r","partition":4,"replicas":[3]},{"topic":"t8r","partition":5,"replicas":[3]}]}' > move45.json
echo '{"version":1,"partitions":[{"topic":"t8r","partition":2,"replicas":[3]},{"topic":"t8r","partition":3,"replicas":[3]}]}' > move23.json
reassign() {
  t0=$(date +%s.%N)
  $K/bin/kafka-reassign-partitions.sh --bootstrap-server $B --reassignment-json-file $1 --execute $2
  while $K/bin/kafka-reassign-partitions.sh --bootstrap-server $B --reassignment-json-file $1 --verify | grep -q "still in progress"; do sleep 0.5; done
  echo "用时 $(python3 -c "print(round($(date +%s.%N)-$t0,1))") 秒"
}
reassign move45.json "--throttle 5000000"
reassign move23.json ""
ls -d /opt/kdata/cluster/b*/t8r-*
