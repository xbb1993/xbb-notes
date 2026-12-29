#!/bin/bash
# 专题 7 实验：一个线程写、另一个线程读——停不下来的线程、两个线程都读到旧值、volatile 的代价与它保证不了的事、不加同步地发布对象
# 用法：把本脚本和 JmmExp.java 放在同一目录，执行 ./t07.sh（OpenJDK 17，Linux，至少 2 个核，约 1 分钟）
export LC_ALL=C.UTF-8; unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J=${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin   # 指向 JDK 17 的安装目录
$J/java -version 2>&1 | head -1
echo "CPU 核数：$(nproc)，架构：$(uname -m)"
mkdir -p out && $J/javac -nowarn -d out JmmExp.java
R="$J/java -cp out JmmExp"

echo "#### 1) 靠标志位停下的线程：默认方式运行（plain 普通字段，volatile，以及普通字段但循环里多一句打印、一个空同步块、一次 sleep）"
for k in plain volatile print sync sleep; do $R stop $k; done

echo "#### 2) 仍是普通字段，换两种运行方式"
echo "== 只解释执行 -Xint";                          $J/java -Xint -cp out JmmExp stop plain
echo "== 只用 C1 编译器 -XX:TieredStopAtLevel=1";     $J/java -XX:TieredStopAtLevel=1 -cp out JmmExp stop plain

echo "#### 3) 两个线程各写一个变量、再读对方的（普通字段跑两次，volatile 跑一次）"
$R dekker plain; $R dekker plain; $R dekker volatile

echo "#### 4) 两个线程对同一个计数器各加 2000 万次"
for k in plain volatile sync atomic; do $R count $k; done

echo "#### 5) 普通字段与 volatile 字段：读写各要多久"
$R cost

echo "#### 6) 不加同步地把新对象交给另一个线程"
$R publish plain; $R publish final
echo "== 构造函数第一行就把 this 交出去"
$J/java -Dseconds=5 -cp out JmmExp publish escape; $J/java -Dseconds=5 -cp out JmmExp publish escape-final
