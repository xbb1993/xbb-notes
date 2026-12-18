#!/bin/bash
# 专题 9 共享组实验（Kafka 4.4.0，1 控制器 + 3 broker：先 ./cluster.sh start）
# 先编译：javac -cp "$K/libs/*" -d cls ShareExp.java
K=${K:-/opt/kx/kafka_2.13-4.4.0}; B=localhost:9201; CLS=${CLS:-./cls}
mk() {  # mk 主题 分区数 条数 [特殊记录...]：value 为序号，key 为 m0～m9；特殊记录的 key 为 m0
  local t=$1 p=$2 n=$3; shift 3
  $K/bin/kafka-topics.sh --bootstrap-server $B --create --topic $t --partitions $p >/dev/null 2>&1
  { python3 -c "
for i in range($n): print(f'm{i%10}\t{i}')"; for s in "$@"; do printf 'm0\t%s\n' "$s"; done; } |
  $K/bin/kafka-console-producer.sh --bootstrap-server $B --topic $t --reader-property parse.key=true --reader-property key.separator=$'\t' >/dev/null 2>&1
}
gcfg() { $K/bin/kafka-configs.sh --bootstrap-server $B --entity-type groups --entity-name $1 --alter --add-config "$2"; }
run() { java -Dstdout.encoding=UTF-8 -cp "$CLS:$K/libs/*" ShareExp "$@" 2>/dev/null; }
R=$(date +%s)

echo "== 1. 2 个分区、6 个实例：消费者组 vs 共享组（每条处理 10 ms，共 3000 条）"
mk a$R 2 3000
run classic a$R gc$R 6 10 3000
gcfg gs$R share.auto.offset.reset=earliest
run share a$R gs$R 6 10 3000 share.acquire.mode=record_limit max.poll.records=50

echo "== 2. 确认类型与死信：release-1 每次都释放，reject-1 直接拒绝"
mk b$R 1 200 release-1 reject-1
$K/bin/kafka-topics.sh --bootstrap-server $B --create --topic dlq.b$R --partitions 1 >/dev/null 2>&1
$K/bin/kafka-configs.sh --bootstrap-server $B --entity-type topics --entity-name dlq.b$R --alter --add-config errors.deadletterqueue.group.enable=true  # 打在死信主题上：允许共享组往里写
gcfg gb$R "share.auto.offset.reset=earliest,errors.deadletterqueue.topic.name=dlq.b$R"
run share b$R gb$R 2 2 201   # 期望 201 = 200 条正常 + reject-1；release-1 超限后被归档，不计入
$K/bin/kafka-console-consumer.sh --bootstrap-server $B --topic dlq.b$R --from-beginning --max-messages 2 --timeout-ms 20000 \
  --formatter-property print.headers=true 2>/dev/null

echo "== 3. 卡住超过锁期：hang-1 第一次投递时睡 18 秒（锁 15 秒）"
mk c$R 1 200 hang-1
gcfg gh$R "share.auto.offset.reset=earliest,share.record.lock.duration.ms=15000"
run share c$R gh$R 2 2 201 x.lock.ms=15000 max.poll.records=10 share.acquire.mode=record_limit
