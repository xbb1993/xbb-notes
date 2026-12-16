#!/bin/bash
# 专题 3 实验（Kafka 4.4.0 单节点，先运行 ./single.sh start）
# 1) 段文件与稀疏索引  2) 写入期间 broker 的 fsync 统计  3) acks=1 写完立即 kill -9，重启后核对条数
K=${K:-/opt/kx/kafka_2.13-4.4.0}; D=/opt/kdata/single
# 1) 段大小 1 MB，写 2 万条带 key 的虚构电表读数
$K/bin/kafka-topics.sh --bootstrap-server localhost:9092 --create --topic t3.seg --partitions 1 --config segment.bytes=1048576
python3 -c '
import json
for i in range(20000):
    m=f"m{i%1000}"
    print(m+"\t"+json.dumps({"meter":m,"energy_kwh":1000+i*0.1,"pad":"x"*120}))' > /tmp/recs.txt
$K/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic t3.seg \
  --reader-property parse.key=true --reader-property key.separator=$'\t' < /tmp/recs.txt
ls -la $D/t3.seg-0/
$K/bin/kafka-dump-log.sh --files $D/t3.seg-0/00000000000000000000.log | head -4
$K/bin/kafka-dump-log.sh --files $D/t3.seg-0/00000000000000000000.index | head -5
$K/bin/kafka-dump-log.sh --files $D/t3.seg-0/00000000000000000000.timeindex | head -4

# 2) 跟踪 fsync：每秒 1 万条、共 30 万条、acks=all、段 10 MB
$K/bin/kafka-topics.sh --bootstrap-server localhost:9092 --create --topic t3fs --partitions 1 --config segment.bytes=10485760
PID=$(pgrep -f 'kafka.Kafka' | head -1)
timeout 75 strace -f -qq -y -e trace=fsync,fdatasync,msync -p $PID -o /tmp/fs.txt &
sleep 3
$K/bin/kafka-producer-perf-test.sh --topic t3fs --num-records 300000 --record-size 200 --throughput 10000 \
  --producer-props bootstrap.servers=localhost:9092 acks=all
wait
grep -oE '<[^>]+>' /tmp/fs.txt | sed -E 's#'$D'/##; s#[0-9]{20}#N#' | sort | uniq -c | sort -rn
ls $D/t3fs-0/*.log | wc -l

# 3) acks=1 写 20 万条后立即 kill -9，重启后看条数与恢复日志
$K/bin/kafka-topics.sh --bootstrap-server localhost:9092 --create --topic t3kill --partitions 1
$K/bin/kafka-producer-perf-test.sh --topic t3kill --num-records 200000 --record-size 200 --throughput -1 \
  --producer-props bootstrap.servers=localhost:9092 acks=1
kill -9 $(pgrep -f 'kafka.Kafka'); sleep 2
./single.sh start
$K/bin/kafka-get-offsets.sh --bootstrap-server localhost:9092 --topic t3kill
grep "Recovering unflushed segment" $K/logs/server.log | tail -3
