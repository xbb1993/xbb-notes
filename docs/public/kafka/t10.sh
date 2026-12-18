#!/bin/bash
# 专题 10 失败处理实验（Kafka 4.4.0，1 控制器 + 3 broker：先 ./cluster.sh start）
# 先编译：javac -cp "$K/libs/*" -d cls FailExp.java
K=${K:-/opt/kx/kafka_2.13-4.4.0}; B=localhost:9201; CLS=${CLS:-./cls}
run() { java -Dstdout.encoding=UTF-8 -cp "$CLS:$K/libs/*" FailExp "$@" 2>/dev/null; }
mkt() { for t in "$@"; do $K/bin/kafka-topics.sh --bootstrap-server $B --create --topic $t --partitions 1 >/dev/null 2>&1; done; }
R=$(date +%s)
echo "== 1. 原地阻塞重试";            mkt b$R;            run blocking b$R
echo "== 2. 转重试主题（非阻塞重试）"; mkt r$R r$R-retry;  run retrytopic r$R | grep -E "重试|#(9|10|11|29)\b|增量"
echo "== 3. 毒消息：一条反序列化不了的记录"; mkt p$R;      run poison p$R
echo "== 4. 数据库停摆 10 秒：重试 3 次后转死信"; mkt d$R d$R-dlt; run outage-dlq d$R
echo "== 5. 数据库停摆 10 秒：暂停分区";          mkt q$R;         run outage-pause q$R
