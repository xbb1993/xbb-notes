#!/bin/bash
# 专题 11 实验：HashMap 的初始容量与树化、两个线程同时写 HashMap 的后果、ConcurrentHashMap 的复合操作、三种 Map 的吞吐、扩容时读被卡多久、computeIfAbsent 的两个坑
# 用法：把本脚本和 MapExp.java 放在同一目录，执行 ./t11.sh（OpenJDK 17，Linux，至少 2 个核；第 6 部分要约 3 GB 内存；约 3 分钟）
export LC_ALL=C.UTF-8; unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J=${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin   # 指向 JDK 17 的安装目录
J21=${JDK21_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}/bin  # 可选：没有就跳过对应的部分
$J/java -version 2>&1 | head -1
echo "CPU 核数：$(nproc)，架构：$(uname -m)"
mkdir -p out && $J/javac -nowarn -d out MapExp.java
R="$J/java -cp out MapExp"

echo "#### 1) 初始容量"
$J/java --add-opens java.base/java.util=ALL-UNNAMED --add-opens java.base/java.util.concurrent=ALL-UNNAMED -cp out MapExp capacity
if [ -x $J21/javac ]; then
  mkdir -p nh && cat > nh/NH.java <<'JAVA'
import java.util.HashMap;
public class NH {
    public static void main(String[] a) throws Exception {
        HashMap<Integer, Integer> m = HashMap.newHashMap(1000);     // JDK 19 新增：按"要放多少个键"给容量
        java.lang.reflect.Field f = HashMap.class.getDeclaredField("table"); f.setAccessible(true);
        for (int i = 0; i < 1000; i++) m.put(i, i);
        System.out.println("  HashMap.newHashMap(1000) 放进 1000 个键之后，桶数组的长度：" + ((Object[]) f.get(m)).length);
    }
}
JAVA
  echo "== $($J21/java -version 2>&1 | head -1)"
  $J21/javac -d nh nh/NH.java && $J21/java --add-opens java.base/java.util=ALL-UNNAMED -cp nh NH
  echo "  同一个文件用 JDK 17 编译：$($J/javac -d nh nh/NH.java 2>&1 | grep -m1 -o 'error: cannot find symbol' || echo 通过)"
fi

echo "#### 2) 大量键的哈希值相同时的查找"
$R tree

echo "#### 3) 两个线程同时写一个 HashMap"
$R race plain 20
$R race collide 100
echo "== 边放边删（桶在链表和红黑树之间来回变）。每一轮单独起一个 JVM，堆只给 256 MB；卡死的那几轮各要等 5 秒"
mixrounds() {   # $1 = mix（HashMap）或 mix-chm（ConcurrentHashMap）
  cce=0; hung=0; oom=0; clean=0; detail=""; where=""
  for i in 1 2 3 4 5 6 7 8 9 10; do
    out=$($J/java -Xmx256m -XX:+ExitOnOutOfMemoryError -cp out MapExp race $1 1 2>&1); rc=$?
    if [ $rc -eq 3 ]; then oom=$((oom+1))                    # 堆耗尽时 JVM 以退出码 3 结束
    else
      bad=0
      echo "$out" | grep -q "ClassCastException=" && { cce=$((cce+1)); bad=1; }
      echo "$out" | grep -q "卡死 1 轮" && { hung=$((hung+1)); bad=1; }
      [ $bad -eq 0 ] && clean=$((clean+1))
    fi
    [ -z "$detail" ] && detail=$(echo "$out" | grep -A1 "第一个带调用栈的异常")
    [ -z "$where" ] && where=$(echo "$out" | grep "还没结束")
  done
  [ -n "$detail" ] && echo "$detail"
  [ -n "$where" ] && echo "$where"
  echo "  $2：两个线程在 64 个桶上各做 100 万次随机的放和删，共 10 轮：抛 ClassCastException 的 $cce 轮，有线程卡死的 $hung 轮，把堆耗尽的 $oom 轮，正常结束的 $clean 轮"
}
mixrounds mix HashMap
mixrounds mix-chm ConcurrentHashMap

echo "#### 4) 先查后写，与原子方法"
$R compound

echo "#### 5) 三种 Map 的吞吐（10 万个键，每组 3 秒）"
for p in 90 10; do $R bench hashmap 1 $p; for k in sync chm; do for t in 1 2; do $R bench $k $t $p; done; done; done

echo "#### 6) 一个线程不停插入时，另一个线程的读被卡多久（堆给到 3 GB，全程不发生垃圾回收；每种跑 2 遍）"
for i in 1 2; do for k in sync chm; do
  $J/java -Xms3g -Xmx3g -Xmn2g -Xlog:gc:file=gc-$k.log -cp out MapExp resizelag $k
  echo "    （这一遍垃圾回收 $(grep -c Pause gc-$k.log) 次）"
done; done

echo "#### 7) computeIfAbsent 里做慢操作，会挡住谁"
$R bin

echo "#### 8) 在 computeIfAbsent 的函数里再改同一个 Map"
$R recursive

echo "#### 9) ArrayList 与 LinkedList"
$R lists
