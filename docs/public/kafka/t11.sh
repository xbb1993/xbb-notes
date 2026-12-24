#!/bin/bash
# 先编译：javac -cp "$K/libs/*" -d cls ReplExp.java（cluster.sh 放在当前目录）
# 专题 11 复制实验（Kafka 4.4.0，1 控制器 + 3 broker：先 ./cluster.sh start）
K=${K:-/opt/kx/kafka_2.13-4.4.0}; B=localhost:9201,localhost:9202,localhost:9203; CLS=${CLS:-./cls}
X='JAVA_TOOL|_JAVA'
mk() { $K/bin/kafka-topics.sh --bootstrap-server $B --create --topic $1 --replica-assignment 1:2:3 "${@:2}" 2>&1 | grep -v -E "$X"; }
desc() { $K/bin/kafka-topics.sh --bootstrap-server $B --describe --topic $1 2>/dev/null | grep Partition: | sed 's/\t/ /g;s/  */ /g'; }
watch_isr() {  # 每秒打一行：时间、leader、ISR、ELR；$2 秒
  local s=$(date +%s.%N); for i in $(seq 1 $2); do
    printf '%5.1fs %s\n' $(echo "$(date +%s.%N)-$s"|bc) "$(desc $1 | grep -o 'Leader: [^ ]*\|Isr: [^ ]*\|Elr: [^ ]*' | tr '\n' ' ')"; sleep 1; done; }
prod() { java -Dstdout.encoding=UTF-8 -Dstart=${START:-0} -cp "$CLS:$K/libs/*" ReplExp produce "$@" 2>/dev/null; }
verify() { java -Dstdout.encoding=UTF-8 -cp "$CLS:$K/libs/*" ReplExp verify "$@" 2>/dev/null; }
stopb() { pkill -TERM -f "/opt/kdata/cluster/b$1.properties"; while pgrep -f "/opt/kdata/cluster/b$1.properties" >/dev/null; do sleep 1; done; }  # 正常关闭
startb() { ./cluster.sh startb $1 >/dev/null 2>&1; }
R=$(date +%s)
# 每个场景结束后集群应恢复为 3 个 broker 全部运行
echo "== 1. ISR 收缩与 min.insync.replicas=2：先后 kill 3、2，再拉起"
T=a$R; mk $T --config min.insync.replicas=2
prod $T all 65 200 /tmp/ack1.txt > /tmp/prod1.txt &
sleep 10; ./cluster.sh kill 3; sleep 15; ./cluster.sh kill 2; sleep 15; startb 2 & startb 3 & wait
grep -E '^ *(1[0-9]|2[0-9]|5[0-9])s|结束' /tmp/prod1.txt; verify $T /tmp/ack1.txt
echo "== 2. follower 卡住时，acks=1 照常确认但高水位停住"
T=b$R; mk $T
java -cp "$CLS:$K/libs/*" ReplExp hw $T 40 2>/dev/null > /tmp/hw2.txt &
sleep 1; prod $T 1 35 200 /tmp/ack2.txt > /tmp/prod2.txt &
sleep 8; P=$(pgrep -f b3.properties); kill -STOP $P; sleep 16; kill -CONT $P; wait; cat /tmp/hw2.txt
echo "== 3. leader 宕机前 follower 落后 3 秒：acks=1 vs acks=all"
for acks in 1 all; do T=c$acks$R; mk $T
  prod $T $acks 20 1000 /tmp/ack3.txt > /tmp/prod3.txt & sleep 6
  P2=$(pgrep -f b2.properties); P3=$(pgrep -f b3.properties); kill -STOP $P2 $P3; sleep 3; ./cluster.sh kill 1; kill -CONT $P2 $P3; wait
  echo "acks=$acks"; verify $T /tmp/ack3.txt; startb 1; done
echo "== 4. unclean 选主丢数据（min.insync.replicas=1）"
T=d$R; mk $T
START=0 prod $T all 5 200 /tmp/ack4a.txt | tail -1
./cluster.sh kill 2; ./cluster.sh kill 3; sleep 12
START=100000 prod $T all 5 200 /tmp/ack4b.txt | tail -1          # 只有 broker 1 有这 1000 条
./cluster.sh kill 1; sleep 12; startb 3; sleep 5; desc $T        # 落后的 3 回来：没有 leader
$K/bin/kafka-configs.sh --bootstrap-server localhost:9203 --entity-type topics --entity-name $T --alter --add-config unclean.leader.election.enable=true
startb 1; startb 2; sleep 30; desc $T
cat /tmp/ack4a.txt /tmp/ack4b.txt > /tmp/ack4.txt; verify $T /tmp/ack4.txt
grep -h "$T" $K/logs/server.log | grep "below high watermark"
echo "== 5. ELR：正常关闭 3、2、1 后只启动 2（min.insync.replicas=2）"
T=e$R; mk $T --config min.insync.replicas=2
START=0 prod $T all 4 200 /tmp/ack5.txt | tail -1
stopb 3; stopb 2; sleep 3; desc $T; stopb 1; startb 2; sleep 6; desc $T
startb 1; startb 3; sleep 8; verify $T /tmp/ack5.txt
echo "== 6. ISR 低于 min.insync.replicas 时，acks=1 的数据高水位也不前进"
T=f$R; mk $T --config min.insync.replicas=2
stopb 2; stopb 3; sleep 2; prod $T 1 4 200 /tmp/ack6.txt | tail -1
java -cp "$CLS:$K/libs/*" ReplExp hw $T 2 2>/dev/null | tail -1
startb 2; sleep 8; java -cp "$CLS:$K/libs/*" ReplExp hw $T 2 2>/dev/null | tail -1; startb 3
echo "== 7. 新 leader 按副本列表顺序选，不比较数据新旧：冻结 broker 2 三秒（仍在 ISR），只有 broker 3 跟上，再 kill leader 1"
for asg in 1:2:3 1:3:2; do T=g$(echo $asg|tr -d :)$R
  $K/bin/kafka-topics.sh --bootstrap-server $B --create --topic $T --replica-assignment $asg
  prod $T 1 14 1000 /tmp/ack7.txt > /dev/null & sleep 5
  P2=$(pgrep -f b2.properties); kill -STOP $P2; sleep 3; ./cluster.sh kill 1; kill -CONT $P2; wait
  echo "副本列表 $asg"; desc $T; verify $T /tmp/ack7.txt; startb 1; sleep 5; done
