#!/bin/bash
# 专题 4 实验：编译并运行 ProducerExp.java（Kafka 4.4.0 单节点，先运行 ./single.sh start）
K=${K:-/opt/kx/kafka_2.13-4.4.0}
mkdir -p cls && javac -proc:none -encoding UTF-8 -cp "$K/libs/*" -d cls ProducerExp.java
run() { java -Dstdout.encoding=UTF-8 -cp "cls:$K/libs/*" ProducerExp "$@"; }
$K/bin/kafka-topics.sh --bootstrap-server localhost:9092 --create --topic t4 --partitions 6
# 1) 不限速 30 万条：压缩 × linger.ms
for c in none lz4 zstd; do for l in 0 5 50; do echo "-- $c linger.ms=$l"; run t4 300000 1000 -1 compression.type=$c linger.ms=$l; done; done
for c in none zstd; do echo "-- $c linger.ms=50 batch.size=131072"; run t4 300000 1000 -1 compression.type=$c linger.ms=50 batch.size=131072; done
# 2) 固定每秒 2000 条：linger.ms 对延迟与批大小的影响
for l in 0 5 50 200; do echo "-- linger.ms=$l"; run t4 20000 1000 2000 linger.ms=$l; done
# 3) 带 key 与不带 key
run t4 20000 1000 2000; run t4 20000 0 2000
# 4) 缓冲区满：发送中途暂停 broker 12 秒
BP=$(pgrep -f 'kafka.Kafka')
( run t4 100000 1000 5000 buffer.memory=1048576 max.block.ms=3000 delivery.timeout.ms=10000 request.timeout.ms=5000 ) &
sleep 5; kill -STOP $BP; sleep 12; kill -CONT $BP; wait
