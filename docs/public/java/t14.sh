#!/usr/bin/env bash
# 专题 14 的实验脚本：隔离、ThreadLocal、中断与停机（JDK 17；约 1 分 20 秒）
# 用法：把 IsoExp.java 和本脚本放在同一个空目录里，执行 ./t14.sh
# 数据是虚构的"电表读数服务"场景；耗时每次运行都会有出入
export LC_ALL=C.UTF-8
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J="${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin"
cd "$(dirname "$0")" || exit 1
"$J/java" -version 2>&1 | head -1
echo "CPU 个数：$(nproc)"
mkdir -p out && "$J/javac" -d out IsoExp.java || exit 1
R="$J/java -cp out IsoExp"

echo; echo "#### 1) 一个依赖变慢，另一个接口会怎样（每种约 13 秒）"
for m in shared pools sem sem-blocking; do $R slow $m; echo; done

echo "#### 2) 线程本地变量串数据"
echo "  处理完不清理："; $R mix
echo "  处理完 remove()："; $R mixfix

echo; echo "#### 3) 线程身上那张表里有什么"
$J/java --add-opens java.base/java.lang=ALL-UNNAMED -cp out IsoExp table

echo; echo "#### 4) 线程本地变量占住的内存"
for m in static dropped remove; do $R leak $m; done

echo; echo "#### 5) 跨线程传递"
$R pass

echo; echo "#### 6) 中断的效果"
$R interrupt

echo; echo "#### 7) shutdown 与 shutdownNow"
$R shutdown

echo; echo "#### 8) 收到终止信号时，排队的任务去了哪里（100 个任务，每个 100 毫秒，4 个线程，0.5 秒后发信号）"
serve() { # 模式 信号
  $R serve "$1" done.txt > serve.log 2>&1 &
  JP=$!
  for i in $(seq 100); do grep -q "已接受" serve.log 2>/dev/null && break; sleep 0.05; done
  sleep 0.5; T0=$(date +%s%N)
  kill -"$2" "$(grep -o 'READY pid=[0-9]*' serve.log | cut -d= -f2)"
  wait $JP 2>/dev/null; CODE=$?
  grep -v READY serve.log | grep -v "Exception\|^	at\|^Caused\|\.\.\. [0-9]* more"
  echo "    信号发出后 $(( ($(date +%s%N) - T0) / 1000000 )) 毫秒进程结束，退出码 $CODE；实际做完 $(wc -c < done.txt) 个"
}
echo "  (1) 没有停机钩子，kill -TERM"; serve none TERM
echo "  (2) 停机钩子里 shutdown() 后最多等 10 秒，kill -TERM"; serve hook TERM
echo "  (3) 停机钩子里最多只等 0.5 秒，kill -TERM"; serve hook-short TERM
echo "  (4) 有停机钩子，kill -KILL"; serve hook KILL
echo; echo "完成"
