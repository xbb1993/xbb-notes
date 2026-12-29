#!/bin/bash
# 专题 10 实验：park 的许可、排队与插队、几种锁的吞吐、可中断与超时、Condition、读写锁、Semaphore、死锁的制造与定位、线程转储
# 用法：把本脚本和 AqsExp.java 放在同一目录，执行 ./t10.sh（OpenJDK 17，Linux，至少 2 个核，约 3 分钟）
export LC_ALL=C.UTF-8; unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J=${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin   # 指向 JDK 17 的安装目录
$J/java -version 2>&1 | head -1
echo "CPU 核数：$(nproc)，架构：$(uname -m)"
mkdir -p out && $J/javac -nowarn -d out AqsExp.java
R="$J/java -cp out AqsExp"

echo "#### 1) park / unpark 的许可"
$R park

echo "#### 2) 排队的顺序，以及刚释放就再抢会不会插队"
$R queue nonfair; $R queue fair

echo "#### 3) 几种锁的吞吐：锁内很短（1、2、4 个线程，每组 3 秒）"
for k in spin mutex reentrant fair sync; do for t in 1 2 4; do $R locks $k $t 10 10; done; done

echo "#### 4) 几种锁的吞吐：锁内较长（约 2 微秒）"
for k in spin reentrant fair sync; do for t in 1 2 4; do $R locks $k $t 1000 10; done; done

echo "#### 5) 等锁时可中断、可超时"
$R interrupt

echo "#### 6) Condition：signal 之后"
$R cond

echo "#### 7) 只有读的时候：互斥锁、读写锁的读锁、StampedLock 的乐观读（读很短 / 读较长）"
for w in 10 2000; do for k in sync reentrant rwlock stamped; do for t in 1 2; do $R rw $k $t $w; done; done; done

echo "#### 8) 读写锁的规则"
$R rwrules

echo "#### 9) Semaphore"
$R sem

echo "#### 10) 死锁：两把锁、两个线程、顺序相反"
$R deadlock ordered
for k in sync lock; do
  $J/java -Dhold=6 -cp out AqsExp deadlock $k > dl-$k.out 2>&1 &
  while ! grep -q READY dl-$k.out 2>/dev/null; do sleep 0.5; done
  pid=$(grep -o 'pid=[0-9]*' dl-$k.out | cut -d= -f2); grep -v READY dl-$k.out
  echo "== jstack 输出末尾的死锁报告（$k）"
  $J/jstack $pid | sed -n '/Found one Java-level deadlock/,$p' | grep -vE 'Lambda|Thread\.run'
  wait
done

echo "#### 11) 线程转储里等 ReentrantLock、等 Condition、等阻塞队列的线程"
$J/java -XX:StartFlightRecording=filename=aqs.jfr -Dhold=6 -cp out AqsExp dump > dump.out 2>&1 &
while ! grep -q READY dump.out 2>/dev/null; do sleep 0.5; done
pid=$(grep -o 'pid=[0-9]*' dump.out | cut -d= -f2)
$J/jstack -l $pid > jstack-l.txt; $J/jstack $pid > jstack.txt
awk -v RS= '/^"(flush-holder|update-waiter-1|flush-listener|queue-consumer)"/ { print; print "" }' jstack-l.txt | grep -vE 'Lambda|Thread\.run'
echo "== 谁持有这把锁：jstack -l 才会打印"
awk '/^"flush-holder"/{f=1} f&&/Locked ownable synchronizers/{getline a; print "   Locked ownable synchronizers:"; print a; exit}' jstack-l.txt
echo "  不带 -l 的输出里，Locked ownable synchronizers 出现 $(grep -c 'Locked ownable synchronizers' jstack.txt) 次"
wait
echo "== JFR 记录到的挂起事件（jdk.ThreadPark，默认只记超过 20 毫秒的）"
$J/jfr print --events ThreadPark aqs.jfr | grep -E "duration|parkedClass|eventThread" | paste - - - | sed -E 's/ +/ /g'
