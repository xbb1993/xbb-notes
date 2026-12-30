#!/usr/bin/env bash
# 专题 13 的实验脚本：线程数、队列与背压（JDK 17；约 6 分钟，第 5 部分要 512 MB 堆）
# 用法：把 SizingExp.java 和本脚本放在同一个空目录里，执行 ./t13.sh
# 数据是虚构的"电表读数接收服务、入库服务"场景；吞吐、耗时每次运行都会有出入，核数不同结论里的数字也不同
export LC_ALL=C.UTF-8
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J="${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin"
cd "$(dirname "$0")" || exit 1
"$J/java" -version 2>&1 | head -1
echo "CPU 个数：$(nproc)"
mkdir -p out && "$J/javac" -d out SizingExp.java || exit 1
R="$J/java -cp out SizingExp"

echo; echo "#### 1) 纯计算的任务：线程数从 1 到 128"
$R cpu 1 2 4 8 32 128

echo; echo "#### 2) 1 毫秒计算 + 9 毫秒等待的任务：线程数从 2 到 128"
$R io 2 4 8 16 20 32 64 128

echo; echo "#### 3) 下游只有 8 个连接：线程数从 4 到 64"
$R down 4 8 16 32 64

echo; echo "#### 4) 过载 25%（每秒到达 1000，处理能力每秒 800）持续 8 秒：队列长度与按时完成"
for c in 8 80 800 0; do $R queue $c; done
$R queue 0 drop

echo; echo "#### 5) 排队的任务与垃圾回收（堆 512 MB，G1）"
for k in unbounded bounded; do
  $J/java -Xms512m -Xmx512m -Xlog:gc:file=gc-$k.log -cp out SizingExp gc $k
  awk '/Pause/ { n++; v=$NF; sub(/ms/,"",v); sum+=v; if (v+0>max) max=v+0 } /Pause Young/ {y++} /Pause Full/ {f++} /Pause Remark|Pause Cleanup/ {c++}
       END { printf "    GC 日志：停顿 %d 次（年轻代回收 %d 次、并发标记周期里的两个短停顿 %d 次、Full GC %d 次），合计 %.0f 毫秒，最长一次 %.1f 毫秒\n", n, y, c, f, sum, max }' gc-$k.log
done

echo; echo "#### 6) 拒绝策略：8 个线程、队列 80，处理能力每秒 800，提交者想每秒提交 1600，持续 5 秒"
for k in abort caller discard oldest sem sem-tight; do $R policy $k; done
echo "  任务换成每个 200 毫秒："
$R policy caller 200
$R policy sem 200

echo; echo "#### 7) Executors 工厂方法"
$R factories cached
$J/java -Xmx128m -cp out SizingExp factories fixed
$R factories single

echo; echo "#### 8) 运行时调参"
$R tune

echo; echo "#### 9) 接收服务：每个请求 1 毫秒计算 + 8 毫秒等待，每秒到达 1000，队列 100，时限 200 毫秒"
for t in 4 8 12 16 32 64; do $R recv $t 100; done
echo "  下游变慢，等待从 8 毫秒变成 30 毫秒："
for t in 16 40; do $R recv $t 100 1000 30; done

echo; echo "#### 10) 入库服务：每批 0.5 毫秒计算 + 写数据库 30 毫秒，数据库 8 个连接"
for t in 4 8 16 32; do $R ingest $t sem; done
$R ingest 8 caller
$R ingest 8 unbounded
echo; echo "#### 11) 任务在等同一个线程池里的子任务"
$R nested 3
$R nested 4 separate
$J/java -Dhold=8 -cp out SizingExp nested 4 > nested.log 2>&1 &
for i in $(seq 60); do grep -q "READY pid=" nested.log 2>/dev/null && break; sleep 0.5; done
PID=$(grep -o "READY pid=[0-9]*" nested.log | cut -d= -f2)
grep -v "READY" nested.log
"$J/jstack" "$PID" > nested-dump.txt
echo "    jstack 里的一个工作线程（只留状态和关键的几层调用）："
awk '/^"ingest-worker-1"/ { show=1; sub(/ #.*waiting on condition.*/, "  …"); print "    " $0; next }
     /^$/ { show=0 }
     show && /Thread.State|parking to wait for|FutureTask\.|SizingExp\.lambda|runWorker/ { gsub(/\t/, "    "); print "    " $0 }' nested-dump.txt
echo "    jstack 输出里含 deadlock 字样的行数：$(grep -ci deadlock nested-dump.txt)"
wait
echo; echo "完成"
