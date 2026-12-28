#!/bin/bash
# 专题 5 实验：堆内泄漏的定位（低点、类直方图、JFR、堆转储），堆外的几种上涨（OpenJDK 17，Linux）
# 用法：把本脚本和 LeakExp.java、OffHeapExp.java、HprofDom.java、DomTest.java、floor.py、histdiff.py 放在同一目录，执行 ./t05.sh
# 全部跑完约 12 分钟，会在当前目录写出约 2 GB 的堆转储文件（t5_*.hprof），看完可以删掉
export LC_ALL=C.UTF-8; unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J=${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin   # 指向 JDK 17 的安装目录
$J/java -version 2>&1 | head -1
mkdir -p out && $J/javac -nowarn -d out LeakExp.java OffHeapExp.java HprofDom.java DomTest.java
H="-Xms512m -Xmx512m -XX:+UseG1GC"
dom(){ $J/java -Xmx3g -cp out HprofDom "$@" | sed -n '/独占内存最多的顶层对象/,$p'; }
since(){ echo "$(date +%s.%N) - $1" | bc; }

echo "#### 0) 分析工具自测：结构已知的堆"
rm -f t5_domtest.hprof; $J/java -Xmx512m -cp out DomTest t5_domtest.hprof; dom t5_domtest.hprof | head -14

echo "#### 1) 缓存键写错：低点、两次类直方图、堆转储，然后任其耗尽"
rm -f t5_live.hprof t5_oom.hprof
$J/java $H -Xlog:gc*,safepoint:file=t5a.log -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=t5_oom.hprof -cp out LeakExp cache > t5a.out 2>&1 & pid=$!
sleep 30; $J/jcmd $pid GC.class_histogram > t5_h1.txt
sleep 30; $J/jcmd $pid GC.class_histogram > t5_h2.txt; $J/jcmd $pid GC.class_histogram -all > /dev/null
sleep 8;  t0=$(date +%s.%N); $J/jcmd $pid GC.heap_dump $PWD/t5_live.hprof | tail -1; echo "堆转储命令用时 $(since $t0) 秒，文件 $(du -m t5_live.hprof | cut -f1) MB"
wait $pid; echo "进程退出码 $?"; tail -4 t5a.out
echo "-- 每 10 秒的低点"; python3 floor.py t5a.log 10
echo "-- 两次直方图相减"; python3 histdiff.py t5_h1.txt t5_h2.txt 6
echo "-- 诊断命令各让应用停了多久"; grep -E "Safepoint \"(GC_HeapInspection|HeapDumper)" t5a.log | sed -E 's/.*Safepoint "([A-Za-z_]+)".*At safepoint: ([0-9]+) ns.*/  \1 \2 ns/'
echo "-- 耗尽前的 Full GC"; grep -E "Pause Full \(G1 Compaction" t5a.log | grep -E "ms$" | sed -E 's/\[info\]\[gc *\] //' | head -8
echo "-- 支配树"; dom t5_live.hprof

echo "#### 2) 同一个泄漏，开着 JFR：老对象采样；并验证“先转储再退出”"
rm -f t5_leak.jfr t5_oom.hprof
$J/java $H -Xlog:gc*,safepoint:file=t5b.log -XX:StartFlightRecording -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=t5_oom.hprof -XX:+ExitOnOutOfMemoryError -cp out LeakExp cache > t5b.out 2>&1 & pid=$!
sleep 60; $J/jcmd $pid JFR.dump filename=$PWD/t5_leak.jfr path-to-gc-roots=true | tail -1; ls -la t5_leak.jfr | awk '{print "JFR 文件 " $5 " 字节"}'
$J/jfr print --events OldObjectSample t5_leak.jfr > t5_old.txt
echo "采样 $(grep -c 'jdk.OldObjectSample' t5_old.txt) 个，其中引用链经过 LeakExp.latest 的 $(grep -c 'latest : java.lang.Class' t5_old.txt) 个；第一个带引用链的样本："
awk '/jdk.OldObjectSample/{buf=""} {buf=buf"\n"$0} /latest : java.lang.Class/{print buf; exit}' t5_old.txt | head -16
grep -E "Safepoint \"JFROldObject" t5b.log | tail -1 | sed -E 's/.*At safepoint: ([0-9]+) ns.*/找引用链时停了 \1 ns/'
wait $pid; echo "进程退出码 $?"; tail -3 t5b.out

echo "#### 3) 另外几种：线程本地变量、监听器、一次查得太多"
for mode in threadlocal listener; do echo "== $mode"; rm -f t5_$mode.hprof
  $J/java $H -cp out LeakExp $mode > /dev/null 2>&1 & pid=$!
  sleep 35; $J/jcmd $pid GC.heap_dump $PWD/t5_$mode.hprof | tail -1; kill $pid; wait $pid 2>/dev/null; dom t5_$mode.hprof
done
echo "== bigquery：300 万行（不是泄漏，看低点什么时候回落）"
$J/java $H -Xlog:gc:file=t5bq.log -cp out LeakExp bigquery > t5bq.out 2>&1 & pid=$!
sleep 100; kill $pid; wait $pid 2>/dev/null; grep "报表" t5bq.out; python3 floor.py t5bq.log 10; grep -E "Pause Remark" t5bq.log | tail -1
echo "== bigquery：800 万行（直接溢出）"; rm -f t5_bq8.hprof
$J/java $H -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=t5_bq8.hprof -Drows=8000000 -cp out LeakExp bigquery 2>&1 | grep -E "OutOfMemoryError|Heap dump" | head -3; dom t5_bq8.hprof

echo "#### 4) 直接内存：泄漏时 NMT 的差值"
$J/java -Xms256m -Xmx256m -XX:NativeMemoryTracking=summary -Dseconds=40 -Dhold=3 -cp out OffHeapExp direct-leak > t5dl.out 2>&1 & pid=$!
sleep 10; $J/jcmd $pid VM.native_memory baseline | tail -1; sleep 25
$J/jcmd $pid VM.native_memory summary.diff | grep -E "^Total|Java Heap|Other \("; wait $pid; grep "第" t5dl.out
echo "-- 没设上限时，上限等于最大堆"
cat > DirMax.java <<'JAVA'
import java.nio.ByteBuffer; import java.util.*;
public class DirMax { public static void main(String[] a) { List<ByteBuffer> l = new ArrayList<>();
  try { while (true) l.add(ByteBuffer.allocateDirect(1 << 20)); } catch (OutOfMemoryError e) { System.out.println("留住 " + l.size() + " 个 1 MB 的缓冲区后失败：" + e.getMessage()); } } }
JAVA
$J/javac -d out DirMax.java && $J/java -Xmx256m -cp out DirMax && $J/java -Xmx512m -cp out DirMax
echo "-- 释放得晚：持有者在老年代"
$J/java -Xms512m -Xmx512m -XX:+AlwaysPreTouch -XX:+UseG1GC -XX:NativeMemoryTracking=summary -Xlog:gc:file=t5lazy.log -Dseconds=30 -Dhold=8 -cp out OffHeapExp direct-lazy > t5lazy.out 2>&1 & pid=$!
sleep 36; grep VmRSS /proc/$pid/status; $J/jcmd $pid System.trim_native_heap | tail -1; wait $pid; grep "第" t5lazy.out; echo "年轻代回收 $(grep -c 'Pause Young' t5lazy.log) 次"
echo "-- 上限 64 MB，反复申请并丢弃"
for opt in "" "-XX:+DisableExplicitGC" "-XX:+ExplicitGCInvokesConcurrent"; do echo "== ${opt:-默认}"
  $J/java -Xms256m -Xmx256m -XX:MaxDirectMemorySize=64m $opt -Xlog:gc:file=t5churn.log -Dseconds=5 -cp out OffHeapExp direct-churn 2>&1 | grep -E "缓冲区"
  echo "   由 System.gc() 触发的回收：$(grep -c 'System.gc()' t5churn.log) 次"; done

echo "#### 5) 线程泄漏"
$J/java -Xms256m -Xmx256m -XX:NativeMemoryTracking=summary -Dseconds=30 -Dhold=3 -cp out OffHeapExp threads > t5th.out 2>&1 & pid=$!
sleep 8; $J/jcmd $pid VM.native_memory baseline | tail -1; sleep 20
$J/jcmd $pid VM.native_memory summary.diff | grep -E "Thread \(|thread #|stack:"
$J/jcmd $pid Thread.print | grep -E '^"' | sed -E 's/^"([^"]*)".*/\1/' | sed -E 's/^pool-[0-9]+-/pool-N-/; s/#[0-9]+$/#N/' | sort | uniq -c | sort -rn | head -3; wait $pid
PG=/sys/fs/cgroup/pids/jtest   # 要 root 权限和 cgroup v1，否则跳过
if mkdir -p $PG 2>/dev/null && [ -w $PG/pids.max ]; then
  echo "-- 进程数上限 200"; echo 200 > $PG/pids.max
  ( echo $BASHPID > $PG/cgroup.procs; exec $J/java -Xms256m -Xmx256m -Dseconds=30 -cp out OffHeapExp threads 2>&1 | grep -E "失败|pthread_create" | head -2 )
  echo max > $PG/pids.max
fi

echo "#### 6) NMT 看不到的：没有关闭的 Deflater"
$J/java -Xms256m -Xmx256m -XX:NativeMemoryTracking=summary -Dseconds=40 -Dhold=3 -cp out OffHeapExp zip > t5zip.out 2>&1 & pid=$!
seg(){ pmap -x $pid | awk '$3 ~ /^[0-9]+$/ && $2>=60000 && $2<=66000 {n++; r+=$3} END{printf "  64 MB 上下的匿名段 %d 个，常驻合计 %.0f MB\n", n, r/1024}'; }
sleep 10; $J/jcmd $pid VM.native_memory baseline | tail -1; seg; sleep 25
$J/jcmd $pid VM.native_memory summary.diff | grep -E "^Total"; seg; wait $pid; grep "第" t5zip.out
echo "-- 关闭以后常驻内存还不还"
$J/java -Xms256m -Xmx256m -Dseconds=8 -Dhold=6 -cp out OffHeapExp zip-free > t5zf.out 2>&1 & pid=$!
sleep 12; grep VmRSS /proc/$pid/status; $J/jcmd $pid System.trim_native_heap | tail -1; grep VmRSS /proc/$pid/status; wait $pid; grep "第" t5zf.out
