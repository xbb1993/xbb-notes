#!/bin/bash
# 专题 6 实验（Kafka 4.4.0 单节点，先运行 ./single.sh start）
# 自动提交 + 第 N 秒 kill -9，统计重启后的重复与丢失。用法：t06.sh sync|async 每条毫秒 第几秒杀
K=${K:-/opt/kx/kafka_2.13-4.4.0}; MODE=${1:-sync}; WORK=${2:-2}; KILLAT=${3:-12}
mkdir -p cls && javac -proc:none -encoding UTF-8 -cp "$K/libs/*" -d cls AutoCommitExp.java
T=t6ac$(date +%s); G=g$T; R=/tmp/$T
$K/bin/kafka-topics.sh --bootstrap-server localhost:9092 --create --topic $T --partitions 1
seq 0 19999 | $K/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic $T
java -cp "cls:$K/libs/*" AutoCommitExp $T $G $R.a $MODE $WORK & sleep $KILLAT; kill -9 $!; sleep 1
$K/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --describe --group $G   # 崩溃时的已提交位移
t0=$(date +%s.%N); touch $R.b
java -cp "cls:$K/libs/*" AutoCommitExp $T $G $R.b $MODE $WORK & P2=$!
for i in $(seq 1 350); do [ -s $R.b ] && break; sleep 0.2; done
echo "重启后约 $(python3 -c "print(round($(date +%s.%N)-$t0,1))") 秒读到第一条（或超时）"
prev=-1; while true; do n=$(wc -l < $R.b); [ "$n" = "$prev" ] && break; prev=$n; sleep 6; done; kill $P2
python3 - $R.a $R.b <<'PY'
import sys
a={int(x) for x in open(sys.argv[1])}; b={int(x) for x in open(sys.argv[2])}
print("崩溃前处理", len(a), "条；重启后处理", len(b), "条；重复", len(a&b), "条；丢失", 20000-len(a|b), "条")
PY
# 按时间重置位移（只预览）：组里不能有活跃成员
$K/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 --group $G --reset-offsets --by-duration PT10M --topic $T --dry-run
