#!/bin/bash
# 专题 12 幂等与事务实验（Kafka 4.4.0，1 控制器 + 3 broker：先 ./cluster.sh start）
# 先编译：javac -cp "$K/libs/*" -d cls ReplExp.java TxExp.java（cluster.sh 放在当前目录）
K=${K:-/opt/kx/kafka_2.13-4.4.0}; B=localhost:9201,localhost:9202,localhost:9203; CLS=${CLS:-./cls}
mk() { $K/bin/kafka-topics.sh --bootstrap-server $B --create --topic $1 --partitions 1 >/dev/null 2>&1; }
tx() { java -Dstdout.encoding=UTF-8 -cp "$CLS:$K/libs/*" TxExp "$@" 2>/dev/null; }
rp() { java -Dstdout.encoding=UTF-8 -cp "$CLS:$K/libs/*" ReplExp "$@" 2>/dev/null; }
R=$(date +%s)
echo "== 1. 重试造成的重复：leader 卡住 2.5 秒，请求超时 1 秒"
for idem in false true; do mk i$idem$R
  rp produce i$idem$R all 15 1000 /tmp/acki.txt enable.idempotence=$idem request.timeout.ms=1000 delivery.timeout.ms=30000 >/dev/null &
  L=$($K/bin/kafka-topics.sh --bootstrap-server $B --describe --topic i$idem$R 2>/dev/null | grep -o 'Leader: [0-9]*' | cut -d' ' -f2)
  sleep 5; P=$(pgrep -f b$L.properties); kill -STOP $P; sleep 2.5; kill -CONT $P; wait   # 卡住 leader 所在的 broker
  echo "enable.idempotence=$idem"; rp verify i$idem$R /tmp/acki.txt; done
echo "== 2. 提交、中止与隔离级别"; mk b$R; tx basic b$R
echo "== 3. 挂起的事务卡住 read_committed"; mk h$R; tx hang h$R
echo "== 4. 同一个 transactional.id 的旧实例被隔离"; mk f$R; tx fence f$R
echo "== 5. 读 → 处理 → 写，中途崩溃"
mk in$R; rp produce in$R all 3 1000 /tmp/ackin.txt >/dev/null
for m in plain tx; do mk out$m$R
  tx pipe $m in$R out$m$R 1700     # 第一次运行：处理到第 1700 条时崩溃
  tx pipe $m in$R out$m$R 0        # 重启：从已提交位移接着处理
  tx count out$m$R; done
