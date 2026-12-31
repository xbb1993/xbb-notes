#!/usr/bin/env bash
# 专题 15 的实验脚本：CompletableFuture 与 ForkJoinPool（JDK 17；约 1 分 20 秒）
# 用法：把 CfExp.java 和本脚本放在同一个空目录里，执行 ./t15.sh
# 第 2 部分如果装了 JDK 21、25 会一起对照；数据全部虚构，耗时每次运行都会有出入
export LC_ALL=C.UTF-8
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J="${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin"
cd "$(dirname "$0")" || exit 1
"$J/java" -version 2>&1 | head -1
echo "CPU 个数：$(nproc)"
mkdir -p out && "$J/javac" -d out CfExp.java || exit 1
R="$J/java -cp out CfExp"

echo; echo "#### 1) 回调在哪个线程执行"
$R where
echo "  同样的程序，让 JVM 以为有 4 个 CPU，只看不传线程池的那一行："
$J/java -XX:ActiveProcessorCount=4 -cp out CfExp where | grep "不传线程池"

echo; echo "#### 2) 不传线程池时，任务在哪里执行"
for V in 17 21 25; do
  JV="/usr/lib/jvm/java-$V-openjdk-amd64/bin"; [ $V = 17 ] && JV="$J"; [ -x "$JV/java" ] || continue
  for N in 1 2 4 8; do "$JV/java" -XX:ActiveProcessorCount=$N -cp out CfExp dflt; done
done

echo; echo "#### 3) 公共池被阻塞任务占满（ActiveProcessorCount=4）"
$J/java -XX:ActiveProcessorCount=4 -cp out CfExp starve

echo; echo "#### 4) 递归拆分的任务"
$R fork tpe; $R fork fjp

echo; echo "#### 5) 长短不一的任务"
$R steal

echo; echo "#### 6) ForkJoinPool 里的阻塞"
$R blocker sleep; $R blocker join

echo; echo "#### 7) 异常"
$R error

echo; echo "#### 8) 超时"
$R timeout

echo; echo "#### 9) 取消"
$R cancel

echo; echo "#### 10) 并行查两个接口，总时限 300 毫秒，失败或超时用默认值"
$R compose

echo; echo "#### 11) 每秒 50 个请求，位置接口在第 2～6 秒变慢到 2 秒"
for m in shared cancel bulk; do $R load $m; echo; done

echo "#### 12) 只加载一次的缓存"
$R cache

echo; echo "#### 13) 公共池线程的上下文类加载器（ActiveProcessorCount=4）"
mkdir -p plugin && echo "name=meter-driver" > plugin/driver.properties
$J/java -XX:ActiveProcessorCount=4 -cp out CfExp tccl plugin
echo; echo "完成"
