#!/bin/bash
# 专题 8 实验：synchronized 在对象头里留下什么、没有竞争和有竞争时各要多少代价、锁的粒度、wait/notify、线程转储与 JFR、各版本的差异
# 用法：把本脚本和 SyncExp.java 放在同一目录，执行 ./t08.sh（OpenJDK 17，Linux，至少 2 个核，约 3 分钟）
export LC_ALL=C.UTF-8; unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J=${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin   # 指向 JDK 17 的安装目录
J21=${JDK21_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}/bin; J25=${JDK25_HOME:-/usr/lib/jvm/java-25-openjdk-amd64}/bin   # 可选：没有就跳过对应的部分
$J/java -version 2>&1 | head -1
echo "CPU 核数：$(nproc)，架构：$(uname -m)"
mkdir -p out && $J/javac -nowarn -XDignore.symbol.file -d out SyncExp.java   # 程序用 sun.misc.Unsafe 读对象头，这个选项只是不让 javac 为此报警告
R="$J/java -cp out SyncExp"
FLAGS="-XX:+UnlockExperimentalVMOptions -XX:+UnlockDiagnosticVMOptions -XX:+PrintFlagsFinal -version"

echo "#### 1) 相关参数的默认值"
$J/java $FLAGS 2>/dev/null | grep -E " (UseBiasedLocking|EliminateLocks|DoEscapeAnalysis|AsyncDeflationInterval|GuaranteedAsyncDeflationInterval|MonitorUsedDeflationThreshold) "
echo "== 打开偏向锁 -XX:+UseBiasedLocking"; $J/java -XX:+UseBiasedLocking -version 2>&1 | grep -i warning

echo "#### 2) 对象头在各种状态下的值（最后一步等 Monitor 被收回，约 1 分钟）"
$J/java -Dwatch=70 -cp out SyncExp header
echo "== 每次膨胀的原因：JFR 的 jdk.JavaMonitorInflate 事件（默认关闭，这里打开并把阈值设为 0）"
$J/java "-XX:StartFlightRecording=filename=infl.jfr,jdk.JavaMonitorInflate#enabled=true,jdk.JavaMonitorInflate#threshold=0ms" -cp out SyncExp header > /dev/null 2>&1
$J/jfr print --events JavaMonitorInflate infl.jfr | awk -v RS= '{ c=""; m=""; t=""; n=split($0,L,"\n")
  for (i=1;i<=n;i++) { if (L[i]~/monitorClass =/) { m=L[i]; sub(/.*monitorClass = /,"",m); sub(/ \(.*/,"",m) }
    if (L[i]~/cause =/) { c=L[i]; sub(/.*cause = /,"",c) }  if (L[i]~/eventThread =/) { t=L[i]; sub(/.*eventThread = /,"",t); sub(/ \(.*/,"",t) } }
  printf "  %-18s 原因 %-20s 线程 %s\n", m, c, t }'
echo "== 同一件事用日志看：-Xlog:monitorinflation=trace（每次膨胀一行，带对象的类型）"
$J/java -Xlog:monitorinflation=trace -cp out SyncExp header 2>&1 | grep "inflate(" | cut -c1-140

echo "#### 3) 单线程：加锁本身要多久（各取第 3 轮；最后一行确认那两个共享对象的锁一个没膨胀、一个膨胀着）"
echo "== 默认";                                       $R cost | tail -2
echo "== -XX:-EliminateLocks（不做锁消除和锁粗化）";   $J/java -XX:-EliminateLocks -cp out SyncExp cost | tail -2
echo "== -XX:-DoEscapeAnalysis（不做逃逸分析）";       $J/java -XX:-DoEscapeAnalysis -cp out SyncExp cost | tail -2

echo "#### 4) 抢同一把锁（三个数字：线程数、锁内工作量、锁外工作量），每组 4 秒"
for cfg in "1 10 10" "2 10 10" "1 10 1000" "2 10 1000" "1 1000 10" "2 1000 10"; do $J/java -Dseconds=4 -cp out SyncExp contend $cfg; done

echo "#### 5) 锁的粒度：更新 1024 块电表的状态（每种跑 3 遍，每遍 3 秒；有竞争的那几种每遍差别很大）"
for i in 1 2 3; do
  $J/java -Dthreads=1 -Dseconds=3 -cp out SyncExp stripe meter
  for k in global meter own; do $J/java -Dthreads=2 -Dseconds=3 -cp out SyncExp stripe $k; done
done
echo "== 每块表一把锁时，有多少把锁膨胀过"
$J/java -Xlog:monitorinflation=trace:file=mi.log -Dthreads=2 -Dseconds=3 -cp out SyncExp stripe meter > /dev/null
echo "  膨胀过的 MeterState 锁：$(grep 'inflate(' mi.log | grep -c MeterState) 把（一共 1024 把）"
echo "== 各管各的表，但两个线程的表交错排列（专题 9 再讲）"
$J/java -Dthreads=2 -Dseconds=3 -cp out SyncExp stripe own-mixed

echo "#### 6) wait / notify 的时间线"
$R notify
echo "#### 7) 等 synchronized 的线程能不能被中断"
$R interrupt

echo "#### 8) 线程转储与 JFR：谁持有锁、谁在等"
$J/java -XX:StartFlightRecording=filename=sync.jfr -cp out SyncExp dump > dump.out 2>&1 &
while ! grep -q READY dump.out 2>/dev/null; do sleep 0.5; done
pid=$(grep -o 'pid=[0-9]*' dump.out | cut -d= -f2); sleep 1
$J/jstack $pid > jstack.txt; $J/jcmd $pid Thread.print > tprint.txt
pick() { awk -v RS= '/^"(flush-holder|update-waiter-1|queue-consumer)"/ { print; print "" }' $1 | grep -vE 'Lambda|Thread\.run'; }   # 只取这三个线程的那几段
pick jstack.txt
[ "$(pick jstack.txt | grep -E '^\s+- ')" = "$(pick tprint.txt | grep -E '^\s+- ')" ] && echo "（jcmd Thread.print 里这三个线程关于锁的行与 jstack 相同）"
wait
echo "== JFR 记录到的等锁事件（默认只记超过 20 毫秒的）"
$J/jfr print --events JavaMonitorEnter sync.jfr

echo "#### 9) 拿包装类的对象当锁"
mkdir -p vb && cat > vb/V.java <<'JAVA'
public class V {
    public static void main(String[] a) {
        Integer meterNo = 1000001;            // 虚构的表号
        synchronized (meterNo) { System.out.println("拿一个 Integer 当锁"); }
    }
}
JAVA
$J/javac -d vb vb/V.java 2>&1 | head -4
$J/java -XX:+UnlockDiagnosticVMOptions -XX:DiagnoseSyncOnValueBasedClasses=2 -cp vb V 2>&1 | head -4

n=10
for JX in $J21 $J25; do [ -x $JX/java ] || continue
  echo "#### $n) $($JX/java -version 2>&1 | head -1)"; n=$((n+1))
  for o in -XX:+UseBiasedLocking -XX:-UseBiasedLocking; do echo "== $o"; $JX/java $o -version 2>&1 | head -2; done
  $JX/java $FLAGS 2>/dev/null | grep -E " (LockingMode|UseObjectMonitorTable) "
  w=$($JX/java -XX:+UnlockExperimentalVMOptions -XX:LockingMode=1 -version 2>&1 | grep -iE "warning|error" | head -2); echo "== -XX:LockingMode=1：${w:-没有警告}"
  $JX/java -cp out SyncExp header 2>&1 | grep -vE "^WARNING"
done
