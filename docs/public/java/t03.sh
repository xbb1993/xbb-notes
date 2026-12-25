#!/bin/bash
# 专题 3 实验：G1 的回收循环、停顿目标、大对象、Full GC（OpenJDK 17，Linux）
# 用法：把本脚本和 G1Exp.java、HumColl.java、gcsum.py 放在同一目录，执行 ./t03.sh
export LC_ALL=C.UTF-8; unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J=${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin   # 指向 JDK 17 的安装目录
$J/java -version 2>&1 | head -1
mkdir -p out && $J/javac -nowarn -d out G1Exp.java HumColl.java

echo "== 0) Region 大小随堆变化"
for h in 2048m 2049m 4096m 4097m 8192m 8193m 16384m 16385m 32768m 32769m; do printf "%s: " $h; $J/java -Xmx$h -XX:+PrintFlagsFinal -version 2>/dev/null | grep " G1HeapRegionSize " | awk '{print $4/1048576" MB"}'; done

echo "== 1) 一轮完整的回收循环：300 万条的缓存不断被替换"
rm -f c1.log; $J/java -Xms1g -Xmx1g -Xlog:gc*:file=c1.log -Dentries=3000000 -Dreplace=100 -Dseconds=30 -cp out G1Exp cycle
python3 gcsum.py c1.log 40
grep -E "\]\[gc +\] GC\([0-9]+\) (Pause|Concurrent Mark Cycle)|Old regions" c1.log | sed -n '/Concurrent Start/,/Mixed/p' | head -60
echo "-- 一次年轻代回收的停顿里，扫描记忆集指出的位置与复制对象各占多少（同一负载跑 12 秒，打开阶段明细）"
rm -f c2.log; $J/java -Xms1g -Xmx1g -Xlog:gc*,gc+phases=debug:file=c2.log -Dentries=3000000 -Dreplace=100 -Dseconds=12 -cp out G1Exp cycle > /dev/null
for k in "Scan Heap Roots" "Object Copy"; do grep "$k (ms)" c2.log | awk -v k="$k" '{for(i=1;i<=NF;i++) if($i=="Avg:"){s+=$(i+1);n++}} END{printf "  %s：平均 %.1f ms（%d 次停顿）\n",k,s/n,n}'; done
grep -E "\]\[gc +\] GC\([0-9]+\) Pause Young" c2.log | sed -E 's/.* ([0-9.]+)ms$/\1/' | awk '{s+=$1;n++} END{printf "  整次停顿：平均 %.1f ms（%d 次）\n",s/n,n}'

echo "== 2) 停顿目标 200 / 50 / 10 ms"
for p in 200 50 10; do rm -f p$p.log
  $J/java -Xms1g -Xmx1g -XX:MaxGCPauseMillis=$p -Xlog:gc*:file=p$p.log -Dentries=3000000 -Dreplace=100 -Dseconds=20 -cp out G1Exp cycle | tail -1
  python3 gcsum.py p$p.log 0 | grep -v 顺序
  grep -oE "Eden regions: [0-9]+" p$p.log | awk '{print $3}' | sort -n | awk '{a[NR]=$1;s+=$1} END{printf "  回收前的 Eden：平均 %.0f MB，中位数 %d MB，最大 %d MB\n",s/NR,a[int(NR/2)+1],a[NR]}'
  grep -E "\]\[gc +\] GC\([0-9]+\) Pause Young \((Normal|Concurrent Start)" p$p.log | sed -E 's/.* ([0-9]+)M->.*/\1/' | sort -n | awk '{a[NR]=$1} END{print "  仅年轻代回收之前堆的占用：中位数 "a[int(NR/2)+1]" MB"}'
done

echo "== 3) 大对象的门槛（Region 1 MB）与三组对比"
for tot in 524288 524296 1048576 1048584; do rm -f hs.log; $J/java -Xms512m -Xmx512m -Xlog:gc*:file=hs.log -Dtotal=$tot -cp out G1Exp humsize | tr '\n' ' '; grep "Humongous regions" hs.log | tail -1 | sed -E 's/.*GC\([0-9]+\) //'; done
for args in "map 49152" "map 49153" "list 100000" "list 130000"; do rm -f hc.log; $J/java -Xms512m -Xmx512m -Xlog:gc*:file=hc.log -cp out HumColl $args; grep "Humongous regions" hc.log | tail -1 | sed -E 's/.*GC\([0-9]+\) //'; done
run(){ name=$1; shift; rm -f $name.log; $J/java -Xms512m -Xmx512m -Xlog:gc*:file=$name.log "$@" -cp out G1Exp hum; python3 gcsum.py $name.log 12
  grep -c "Concurrent Undo Cycle [0-9.]*ms" $name.log | sed 's/^/  被撤销的并发周期：/'
  grep "Humongous regions" $name.log | sed -E 's/.*regions: ([0-9]+)->([0-9]+)/\1 \2/' | awk '{b+=$1;a+=$2;n++} END{printf "  大对象 Region：回收前平均 %.0f 个，回收后平均 %.0f 个\n",b/n,a/n}'; }
run hA -Dsize=614400 -Dkeep=20
run hB -XX:G1HeapRegionSize=2m -Dsize=614400 -Dkeep=20
run hC -Dsize=614400 -Dkeep=20 -Drefs=true

echo "== 4) 退化成 Full GC：常驻约 560 MB，替换速率提高 10 倍"
rm -f f1.log; $J/java -Xms1g -Xmx1g -Xlog:gc*:file=f1.log -Dentries=7000000 -Dreplace=1000 -Dseconds=25 -cp out G1Exp cycle
python3 gcsum.py f1.log 45
grep -E "Pause Full|To-space exhausted|Concurrent Mark Abort" f1.log | grep -v "gc,start" | head -8
