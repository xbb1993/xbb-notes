#!/bin/bash
# 速览 16 压测实验（Kafka 4.4.0，1 控制器 + 3 broker：先 ./cluster.sh start）
K=${K:-/opt/kx/kafka_2.13-4.4.0}; B=localhost:9201,localhost:9202,localhost:9203
$K/bin/kafka-topics.sh --bootstrap-server $B --create --topic perf6 --partitions 6 --replication-factor 3 --config min.insync.replicas=2
$K/bin/kafka-topics.sh --bootstrap-server $B --create --topic perf1 --partitions 1 --replication-factor 3 --config min.insync.replicas=2
# 2000 行虚构的电表 JSON 样本，约 68 字节/条
python3 -c "
import random
random.seed(1)
with open('meter.json','w') as f:
  for i in range(2000):
    m=random.randint(1,1000000); f.write('{\"meter\":\"m%d\",\"ts\":\"2026-12-01T%02d:%02d:00Z\",\"energy_kwh\":%.1f}\n'%(m,random.randint(0,23),random.choice([0,15,30,45]),random.uniform(0,99999)))
"
pp() { $K/bin/kafka-producer-perf-test.sh --bootstrap-server $B "$@" 2>/dev/null | tail -1; }
echo "== 不限速：200 字节随机负载";  pp --topic perf6 --num-records 1000000 --record-size 200 --throughput -1 --producer-props acks=all
echo "== 不限速：电表 JSON + lz4";   pp --topic perf6 --num-records 1000000 --payload-file meter.json --throughput -1 --producer-props acks=all compression.type=lz4
echo "== 不限速：单分区";            pp --topic perf1 --num-records 1000000 --payload-file meter.json --throughput -1 --producer-props acks=all compression.type=lz4
for r in 5000 20000 50000 80000; do   # 固定速率下的延迟：每档跑 15 秒
  echo "== 限速 $r 条/秒"; pp --topic perf6 --num-records $((r*15)) --payload-file meter.json --throughput $r --producer-props acks=all compression.type=lz4; done
echo "== 消费者压测"; $K/bin/kafka-consumer-perf-test.sh --bootstrap-server $B --topic perf6 --messages 2000000 --group perfc1 --timeout 60000
$K/bin/kafka-consumer-groups.sh --bootstrap-server $B --describe --group perfc1
du -sb /opt/kdata/cluster/b*/perf1-0      # 100 万条在每个副本上的磁盘占用
