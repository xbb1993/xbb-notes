#!/usr/bin/env bash
# 专题 12 的实验脚本：线程池的工作原理（JDK 17；约 2 分半钟）
# 用法：把 PoolExp.java 和本脚本放在同一个空目录里，执行 ./t12.sh
# 数据是虚构的"电表读数接收服务"场景；吞吐、耗时每次运行都会有出入
export LC_ALL=C.UTF-8
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J="${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin"
cd "$(dirname "$0")" || exit 1
"$J/java" -version 2>&1 | head -1
echo "CPU 个数：$(nproc)"
mkdir -p out && "$J/javac" -d out PoolExp.java || exit 1
R="$J/java -cp out PoolExp"

echo; echo "#### 1) 新建线程与复用线程的成本"
$J/java -XX:NativeMemoryTracking=summary -Dhold=6 -cp out PoolExp cost > cost.log 2>&1 &
for i in $(seq 120); do grep -q "READY pid=" cost.log 2>/dev/null && break; sleep 0.5; done
PID=$(grep -o "READY pid=[0-9]*" cost.log | cut -d= -f2)
grep -v "READY" cost.log
echo "  JVM 自己的内存记账（NMT）里 Thread 一项："
"$J/jcmd" "$PID" VM.native_memory summary 2>/dev/null | grep -A2 "Thread (" | sed 's/^ *-* */    /'
wait

echo; echo "#### 2) 最小例子：依次提交 9 个任务"
$R steps

echo; echo "#### 3) 线程是按需创建的"
$R lazy

echo; echo "#### 4) 几种参数组合的实际效果"
$R shapes

echo; echo "#### 5) 同一波洪峰，三种队列（每种约 13 秒；每 0.1 秒采样一次，这里每 0.5 秒打印一行）"
for k in linked array sync; do $R burst $k; echo; done
echo "  对照：有界队列换成 LinkedBlockingQueue(100)，只看小结"
$R burst linked100 | tail -3
echo

echo "#### 6) 空闲回收后留下的是哪几个线程"
$R shrink

echo; echo "#### 7) 任务抛了异常"
$R exception 2>&1

echo; echo "#### 8) 定时线程池"
$R sched 2>&1

echo; echo "#### 9) 拒绝时的异常信息"
$R reject

echo; echo "#### 10) 线程转储里的线程池（每个线程只留状态和关键的几层调用）"
$J/java -Dhold=10 -cp out PoolExp dump > dump.log 2>&1 &
for i in $(seq 60); do grep -q "READY pid=" dump.log 2>/dev/null && break; sleep 0.5; done
PID=$(grep -o "READY pid=[0-9]*" dump.log | cut -d= -f2)
grep -v "READY" dump.log
"$J/jstack" "$PID" > dump.txt
awk '/^"(recv-worker|notify-worker|ingest-worker|pool-1-thread|flush-timer)/ { show=1; sub(/ #.*waiting on condition.*/, "  …"); print "  " $0; next }
     /^$/ { show=0 }
     show && /Thread.State|parking to wait for|LinkedBlockingQueue\.|SynchronousQueue\.|DelayedWorkQueue\.take\(java.base@[0-9.]*\/ScheduledThreadPoolExecutor.java:1|Thread\.sleep|PoolExp\.lambda|getTask|runWorker/ { gsub(/\t/, "    "); print "  " $0 }' dump.txt
wait
echo; echo "完成"
