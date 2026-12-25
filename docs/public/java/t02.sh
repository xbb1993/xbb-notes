#!/bin/bash
# 专题 2 实验：活对象与停顿、堆大小与回收次数、到达安全点的时间（OpenJDK 17，Linux）
# 用法：把本脚本和 GenExp.java、SafepointExp.java、gcsum.py 放在同一目录，执行 ./t02.sh
export LC_ALL=C.UTF-8; unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J=${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin   # 指向 JDK 17 的安装目录
$J/java -version 2>&1 | head -1
mkdir -p out && $J/javac -nowarn -d out GenExp.java SafepointExp.java

echo "== 1) 年轻代固定 300 MB（只为让几组数据可比），处理完的批多保留 0 / 20 / 100 / 400 批"
for r in 0 20 100 400; do
  rm -f gc_$r.log
  $J/java -Xms1g -Xmx1g -Xmn300m -Xlog:gc*:file=gc_$r.log -Dmeters=1000 -Dretain=$r -Dseconds=15 -cp out GenExp
  python3 gcsum.py gc_$r.log 0 | grep -v 顺序
  grep -E "\] GC\([0-9]+\) Pause Young" gc_$r.log | tail -1
done

echo "== 2) 同一负载（多保留 20 批），只改堆大小"
for h in 128m 256m 1g 4g; do
  rm -f gh_$h.log
  $J/java -Xms$h -Xmx$h -Xlog:gc*:file=gh_$h.log -Dmeters=1000 -Dretain=20 -Dseconds=15 -cp out GenExp
  python3 gcsum.py gh_$h.log 0 | grep -v 顺序
done

echo "== 3) 到达安全点的时间：默认；关掉计数循环里的检查；整块复制 1 GB 数组"
$J/java -Xmx512m -Xlog:safepoint -cp out SafepointExp loop | grep -E "System.gc|心跳|G1CollectFull"
$J/java -Xmx512m -XX:-UseCountedLoopSafepoints -Xlog:safepoint -cp out SafepointExp loop | grep -E "System.gc|心跳|G1CollectFull"
$J/java -Xms3g -Xmx3g -Xlog:safepoint -cp out SafepointExp copy | grep -E "System.gc|心跳|G1CollectFull"
$J/java -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E " (UseCountedLoopSafepoints|LoopStripMiningIter) "
# 可选对照：装了 JDK 8 才跑（JDK 8 默认不在计数循环里放检查）
J8=${JDK8_HOME:-/usr/lib/jvm/java-8-openjdk-amd64}/bin
if [ -x $J8/java ]; then
  $J8/java -version 2>&1 | head -1
  mkdir -p out8 && $J8/javac -nowarn -encoding UTF-8 -d out8 SafepointExp.java
  $J8/java -Dfile.encoding=UTF-8 -Xmx512m -XX:+PrintGCApplicationStoppedTime -cp out8 SafepointExp loop | grep -E "心跳|Stopping threads took: [1-9]"
  $J8/java -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E " UseCountedLoopSafepoints "
fi

echo "== 4) 诊断命令也会全停：jstack、类直方图（默认先做一次全堆回收）、类直方图 -all（不回收，直接遍历）"
$J/java -Xms256m -Xmx256m -Xlog:gc,safepoint -Dseconds=9 -Dmeters=1000 -cp out GenExp > sp.log 2>&1 &
PID=$!; sleep 3; $J/jstack $PID > /dev/null; sleep 1; $J/jcmd $PID GC.class_histogram > /dev/null; sleep 1; $J/jcmd $PID GC.class_histogram -all > /dev/null; wait $PID
grep -E "Safepoint|Pause Full" sp.log | grep -v G1CollectForAllocation

echo "== 5) JDK 8 的日志参数在 17 上"
$J/java -XX:+PrintGCDetails -version 2>&1 | head -1
$J/java -XX:+PrintGCApplicationStoppedTime -version 2>&1 | head -1
