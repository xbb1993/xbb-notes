#!/bin/bash
# 专题 9 实验：计数器的几种写法（锁、原子类、手写 CAS 循环、LongAdder）在不同竞争程度下的吞吐，ABA，伪共享，LongAdder 的内部
# 用法：把本脚本和 CasExp.java、ContendedPair.java 放在同一目录，执行 ./t09.sh（OpenJDK 17，Linux，至少 2 个核，约 3 分钟）
export LC_ALL=C.UTF-8; unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J=${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin   # 指向 JDK 17 的安装目录
$J/java -version 2>&1 | head -1
echo "CPU 核数：$(nproc)，架构：$(uname -m)"
# 程序用 sun.misc.Unsafe 读字段的偏移量，-XDignore.symbol.file 只是不让 javac 为此报警告
mkdir -p out && $J/javac -nowarn -XDignore.symbol.file -d out CasExp.java
# @Contended 是 JDK 内部的注解，编译时要把它所在的包开放出来
$J/javac -nowarn -XDignore.symbol.file --add-exports java.base/jdk.internal.vm.annotation=ALL-UNNAMED -cp out -d out ContendedPair.java
R="$J/java -cp out CasExp"

echo "#### 1) 计数器的四种写法，一刻不停地加（1、2、4 个线程，每组 3 秒）"
for k in sync atomic casloop adder; do for t in 1 2 4; do $R count $k $t; done; done

echo "#### 2) incrementAndGet 在 x86 上被换成一条指令"
$J/java -XX:+UnlockDiagnosticVMOptions -XX:+PrintIntrinsics -Dseconds=1 -cp out CasExp count atomic 1 2>&1 | grep -m1 "getAndAddLong"
$J/java -XX:+UnlockDiagnosticVMOptions -XX:+PrintIntrinsics -Dseconds=1 -cp out CasExp count casloop 1 2>&1 | grep -m1 "compareAndSetLong"
echo "== 关掉这项替换（-XX:DisableIntrinsic=_getAndAddLong），incrementAndGet 退回成 Java 写的 CAS 循环"
for t in 1 2; do $J/java -XX:+UnlockDiagnosticVMOptions -XX:DisableIntrinsic=_getAndAddLong -cp out CasExp count atomic $t; done

echo "#### 3) 两次加一之间隔着别的工作：间隔越大，竞争越轻"
for w in 20 200 2000; do for k in sync atomic adder; do for t in 1 2; do $R count $k $t $w; done; done; done

echo "#### 4) updateAndGet 里的函数会被多执行"
$R lambda

echo "#### 5) ABA"
$R aba

echo "#### 6) 伪共享：两个线程各加各的计数器（2 个线程的每种跑 2 遍）"
$R share adjacent 1
for i in 1 2; do
  for k in adjacent padded objects array-near array-far array-mid; do $R share $k 2; done
  $J/java -XX:-RestrictContended -cp out CasExp share contended 2
done
echo "== 不加 -XX:-RestrictContended，@Contended 对应用自己的类不起作用"
$R share contended 2
$J/java -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E " (ContendedPaddingWidth|RestrictContended) "

echo "#### 7) LongAdder 内部有几个格子，每个对象占多少字节"
$J/java -Dhold=6 --add-opens java.base/java.util.concurrent.atomic=ALL-UNNAMED -cp out CasExp adder > adder.out 2>&1 &
while ! grep -q READY adder.out 2>/dev/null; do sleep 0.5; done
pid=$(grep -o 'pid=[0-9]*' adder.out | cut -d= -f2); sed 's/；READY.*//' adder.out
$J/jcmd $pid GC.class_histogram | grep -E 'atomic\.LongAdder |Striped64\$Cell ' | awk '{printf "  %s：%d 个对象，共 %d 字节，每个 %d 字节\n", $4, $2, $3, $3/$2}'
wait
