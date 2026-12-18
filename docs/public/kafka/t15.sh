#!/bin/bash
# 速览 15 压实实验（Kafka 4.4.0，单机或 cluster.sh 均可；B 指向任一 broker）
# 先编译墓碑生产者：javac -cp "$K/libs/*" -d cls Tomb.java
K=${K:-/opt/kx/kafka_2.13-4.4.0}; B=${B:-localhost:9201}; CLS=${CLS:-./cls}; T=c$(date +%s)
# 段 2 秒就滚动、脏数据比例 1% 就清理、墓碑保留 10 秒：只为了在几十秒内看到效果
$K/bin/kafka-topics.sh --bootstrap-server $B --create --topic $T --partitions 1 --config cleanup.policy=compact \
  --config segment.ms=2000 --config min.cleanable.dirty.ratio=0.01 --config delete.retention.ms=10000
P="$K/bin/kafka-console-producer.sh --bootstrap-server $B --topic $T --reader-property parse.key=true --reader-property key.separator=:"
gen() { for r in $(seq 1 $1); do for m in 0 1 2 3 4; do echo "m$m:r$r-$2"; done; done; }
show() { $K/bin/kafka-console-consumer.sh --bootstrap-server $B --topic $T --from-beginning --timeout-ms 5000 \
  --formatter-property print.key=true --formatter-property print.offset=true 2>/dev/null; }
gen 200 a | $P                                  # m0~m4 各 200 次更新
java -cp "$CLS:$K/libs/*" Tomb $T m4 2>/dev/null  # m4 的墓碑（值为 null）
sleep 3; gen 1 z | $P                           # 再写一轮，让含墓碑的段滚动
sleep 30; echo "== 30 秒后"; show
for i in 1 2; do printf 'm0:r%s-y\nm1:r%s-y\n' $i $i | $P; sleep 3; done
sleep 30; echo "== 再写几条、再等 30 秒后（墓碑应已移除，活动段不压实）"; show
