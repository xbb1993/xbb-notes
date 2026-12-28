#!/bin/bash
# 专题 4 实验：同一份负载换收集器、换堆大小、换参数（OpenJDK 17，Linux）
# 用法：把本脚本和 GcBench.java、BarrierExp.java、gcsum2.py、zcycles.py，以及专题 3 的 G1Exp.java 放在同一目录，执行 ./t04.sh
# 全部跑完约 30 分钟（其中写屏障那一步在 G1 下要五六分钟）。想先快速过一遍：WARM=5 SEC=15 ./t04.sh
# 注意缩短以后统计窗口太小，Parallel 和 Serial 的 Full GC 多半落不进窗口，p99 会显得很好看；笔记里的数字用的是默认的 10 + 40 秒
export LC_ALL=C.UTF-8; unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J=${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin   # 指向 JDK 17 的安装目录
WARM=${WARM:-10}; SEC=${SEC:-40}
$J/java -version 2>&1 | head -1
mkdir -p out && $J/javac -nowarn -d out GcBench.java BarrierExp.java G1Exp.java

bench(){   # bench <标签> <堆> [JVM 参数和 -D 参数...]
  tag=$1; heap=$2; shift 2
  echo "== $tag：堆 $heap $*"
  $J/java -Xms$heap -Xmx$heap "$@" -Xlog:gc*,safepoint:file=$tag.log -Dwarm=$WARM -Dseconds=$SEC -cp out GcBench > $tag.out 2>&1
  grep -E "RESULT|Error|Exception" $tag.out
  python3 gcsum2.py $tag.log $(grep SINCE $tag.out | awk '{print $2}')
}

echo "#### 0) 默认选了哪个收集器，线程数和几个默认值"
$J/java -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E " (UseSerialGC|UseParallelGC|UseG1GC|UseZGC|ParallelGCThreads|ConcGCThreads|G1ConcRefinementThreads|MaxGCPauseMillis|GCTimeRatio) "
$J/java -XX:+UseParallelGC -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E " (GCTimeRatio|GCTimeLimit|GCHeapFreeLimit) "

echo "#### 1) 1 GB 堆，四种收集器"
for gc in Serial Parallel G1 Z; do bench c_$gc 1g -XX:+Use${gc}GC; done
echo "-- ZGC 每一轮回收多长、期间又分配了多少（1 GB 与 2 GB）"
python3 zcycles.py c_Z.log $(grep SINCE c_Z.out | awk '{print $2}')
bench h2g_Z 2g -XX:+UseZGC; python3 zcycles.py h2g_Z.log $(grep SINCE h2g_Z.out | awk '{print $2}')

echo "#### 2) 写屏障：三种写入各要多久"
for gc in Serial Parallel G1 Z; do echo "-- $gc"; $J/java -Xms1g -Xmx1g -XX:+Use${gc}GC -cp out BarrierExp; done
echo "-- 对照：每批替换 0 / 1000 条缓存"
for rep in 0 1000; do for gc in Parallel G1; do bench r${rep}_$gc 1g -XX:+Use${gc}GC -Dreplace=$rep; done; done

echo "#### 3) 堆大小：512 MB、2 GB、4 GB（1 GB 见上）"
for h in 512m 2g 4g; do for gc in Parallel G1 Z; do [ "$h$gc" = "2gZ" ] || bench h${h}_$gc $h -XX:+Use${gc}GC; done; done

echo "#### 4) 停顿目标"
bench p50 1g -XX:+UseG1GC -XX:MaxGCPauseMillis=50

echo "#### 5) 初始堆与预先触碰（只看启动后的前 10 秒）"
for opt in "-Xmx1g" "-Xms1g -Xmx1g" "-Xms1g -Xmx1g -XX:+AlwaysPreTouch"; do
  echo "== $opt"; $J/java $opt -Xlog:gc*:file=xms.log -Dwarm=0 -Dseconds=10 -cp out GcBench | grep -E "RESULT"
  echo "   停顿次数：$(grep -cE "\]\[gc +\] GC\([0-9]+\) Pause" xms.log)"
done
for h in 1g 4g; do for pt in "" "-XX:+AlwaysPreTouch"; do s=$(date +%s.%N); $J/java -Xms$h -Xmx$h $pt -version 2>/dev/null; e=$(date +%s.%N); echo "java -Xms$h -Xmx$h $pt -version 用时 $(echo "$e - $s" | bc) 秒"; done; done

echo "#### 6) 专题 3 那个会 Full GC 的负载（常驻约 560 MB），逐个试办法"
fg(){ name=$1; shift; echo "== $name: $*"; $J/java "$@" -Xlog:gc*,safepoint:file=fg_$name.log -Dentries=7000000 -Dreplace=1000 -Dseconds=25 -cp out G1Exp cycle | tail -1; python3 gcsum2.py fg_$name.log 3 | grep -E "Pause Full|停顿合计"; }
fg base   -Xms1g -Xmx1g
fg conc2  -Xms1g -Xmx1g -XX:ConcGCThreads=2
fg ihop30 -Xms1g -Xmx1g -XX:-G1UseAdaptiveIHOP -XX:InitiatingHeapOccupancyPercent=30
fg resv20 -Xms1g -Xmx1g -XX:G1ReservePercent=20
fg heap15 -Xms1536m -Xmx1536m
fg heap2g -Xms2g -Xmx2g
fg par1g  -Xms1g -Xmx1g -XX:+UseParallelGC

echo "#### 7) 两个工作线程把 2 个核占满"
for gc in Parallel G1 Z; do bench w2_$gc 2g -XX:+Use${gc}GC -Dworkers=2; done

echo "#### 8) 启动参数基线能否正常启动"
mkdir -p base/logs base/dump
$J/java -XX:+UseG1GC -Xms1g -Xmx1g -XX:+AlwaysPreTouch \
  -Xlog:gc*,safepoint:file=base/logs/gc-%p-%t.log:time,uptime,level,tags:filecount=10,filesize=50m \
  -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=base/dump -XX:+ExitOnOutOfMemoryError \
  -XX:ErrorFile=base/logs/hs_err_%p.log -XX:NativeMemoryTracking=summary \
  -Dwarm=1 -Dseconds=2 -cp out GcBench | grep RESULT; ls base/logs

# 下面两段要 root 权限和 cgroup v1（/sys/fs/cgroup/cpu、/sys/fs/cgroup/memory 可写），否则跳过
CG=/sys/fs/cgroup/cpu/jtest; MG=/sys/fs/cgroup/memory/jtest
if mkdir -p $CG $MG 2>/dev/null && [ -w $CG/cpu.cfs_quota_us ]; then
  echo "#### 9) CPU 限额：JVM 看到几个 CPU、默认收集器、停顿被拉长多少"
  for q in -1 150000 100000; do echo $q > $CG/cpu.cfs_quota_us; echo "-- 限额 $q / 100000"
    ( echo $BASHPID > $CG/cgroup.procs; $J/java -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E " (UseSerialGC|UseG1GC|ParallelGCThreads) " ); done
  for q in -1 150000 120000; do echo $q > $CG/cpu.cfs_quota_us; before=$(grep nr_throttled $CG/cpu.stat)
    echo "== 限额 $q / 100000"; ( echo $BASHPID > $CG/cgroup.procs; exec $J/java -Xms1g -Xmx1g -XX:+UseG1GC -Xlog:gc*,safepoint:file=thr.log -Dwarm=5 -Dseconds=20 -cp out GcBench > thr.out 2>&1 )
    grep RESULT thr.out; python3 gcsum2.py thr.log $(grep SINCE thr.out | awk '{print $2}') | grep -E "Normal|停顿合计"; echo "   节流：之前 $before，之后 $(grep nr_throttled $CG/cpu.stat)"
  done; echo -1 > $CG/cpu.cfs_quota_us
  echo "#### 10) ZGC（JDK 17）的 RSS、PSS 与容器统计的用量"
  echo $((1536*1024*1024)) > $MG/memory.limit_in_bytes
  ( echo $BASHPID > $MG/cgroup.procs; exec $J/java -Xms1g -Xmx1g -XX:+UseZGC -Dwarm=3 -Dseconds=14 -cp out GcBench > zcg.out 2>&1 ) &
  sleep 13; pid=$(pgrep -f "cp out GcBench" | head -1)
  grep -E "VmRSS|RssShmem" /proc/$pid/status | tr '\n' ' '; grep -E "^Pss:" /proc/$pid/smaps_rollup
  echo "容器用量 $(( $(cat $MG/memory.usage_in_bytes) / 1048576 )) MB，限额 $(( $(cat $MG/memory.limit_in_bytes) / 1048576 )) MB"
  wait; grep RESULT zcg.out; echo 9223372036854771712 > $MG/memory.limit_in_bytes
fi
