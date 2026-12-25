#!/bin/bash
# 专题 1 实验：内存账本、对象大小、TLAB 与逃逸分析、容器限额（OpenJDK 17，Linux）
# 用法：把本脚本和 MemLedger.java、ObjSize.java、AllocExp.java 放在同一目录，执行 ./t01.sh
# 第 5 部分要用 root 建 cgroup（这里按 cgroup v1 写；v2 的文件名不同），没有权限可以跳过
export LC_ALL=C.UTF-8                       # JDK 17 的 javac/java 默认按系统区域设置编码，源码里有中文，统一成 UTF-8
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS       # 避免环境里预设的 JVM 参数影响结果
J=${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin   # 指向 JDK 17 的安装目录
$J/java -version 2>&1 | head -1
mkdir -p out && $J/javac -nowarn -d out MemLedger.java ObjSize.java AllocExp.java 2>/dev/null

echo "== 1) -Xmx256m 的进程实际占多少：每一步的 RSS，最后看 NMT 账本"
$J/java -Xmx256m -XX:NativeMemoryTracking=summary -DholdMs=30000 -cp out MemLedger > ledger.log 2>&1 &
PID=$!
for i in $(seq 1 40); do grep -q READY ledger.log && break; sleep 1; done
cat ledger.log
$J/jcmd $PID VM.native_memory summary scale=MB
grep -E 'VmRSS|VmSize|Threads' /proc/$PID/status
kill $PID

echo "== 2) 各块内存撞到上限时的报错"
$J/java -Xmx128m -DheapMb=200 -Dthreads=0 -DdirectMb=0 -Dclasses=0 -DholdMs=0 -cp out MemLedger 2>&1 | grep -m1 OutOfMemory; echo "退出码 ${PIPESTATUS[0]}"
$J/java -Xmx256m -DheapMb=10 -Dthreads=0 -DdirectMb=300 -Dclasses=0 -DholdMs=0 -cp out MemLedger 2>&1 | grep -m1 OutOfMemory
$J/java -Xmx256m -XX:MaxMetaspaceSize=24m -DheapMb=10 -Dthreads=0 -DdirectMb=0 -Dclasses=200000 -DholdMs=0 -cp out MemLedger 2>&1 | grep -m1 OutOfMemory

echo "== 3) 一条读数占多少字节：五种存法；类直方图；32 GB 前后"
for m in A B C D E; do $J/java -Xmx1g -cp out ObjSize $m 2>&1 | grep -E "方式|Reading 字段|String 字段" | sort -u; done
$J/java -Xmx1g -DholdMs=15000 -cp out ObjSize A > a.log 2>&1 &
PID=$!; for i in $(seq 1 30); do grep -q READY a.log && break; sleep 1; done
$J/jcmd $PID GC.class_histogram | head -8; kill $PID
for x in 31g 32g; do echo "-Xmx$x"; $J/java -Xmx$x -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E " UseCompressedOops "; $J/java -Xmx$x -cp out ObjSize A 2>&1 | grep 方式; done

echo "== 4) TLAB 与逃逸分析"
for t in 1 2; do $J/java -Xms1g -Xmx1g -cp out AllocExp tlab $t; $J/java -Xms1g -Xmx1g -XX:-UseTLAB -cp out AllocExp tlab $t; done
$J/java -Xms1g -Xmx1g -cp out AllocExp ea
$J/java -Xms1g -Xmx1g -XX:-DoEscapeAnalysis -cp out AllocExp ea

echo "== 5) 容器限额：512 MB 的 cgroup 里 JVM 看到什么；-Xmx400m 会怎样（需要 root，cgroup v1）"
CG=/sys/fs/cgroup/memory/jtest
if mkdir -p $CG 2>/dev/null && echo $((512*1024*1024)) > $CG/memory.limit_in_bytes 2>/dev/null; then
  incg(){ sh -c "echo \$\$ > $CG/cgroup.procs; exec \"\$@\"" sh "$@"; }
  incg $J/java -XshowSettings:system -version 2>&1 | grep -E "Provider|Memory Limit"
  incg $J/java -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E " (MaxHeapSize|InitialHeapSize|UseG1GC|UseSerialGC) "
  incg $J/java -Xmx400m -DheapMb=300 -Dthreads=50 -DdirectMb=200 -Dclasses=100 -DholdMs=1000 -cp out MemLedger; echo "退出码 $?"
  dmesg 2>/dev/null | grep -E "Memory cgroup out of memory" | tail -1
else echo "（没有权限建 cgroup，跳过）"; fi
