#!/usr/bin/env bash
# 专题 16 的实验脚本：线程与 CPU 故障诊断（JDK 17；约 2 分半钟）
# 用法：把 DiagExp.java、hotthreads.sh、flame.py 和本脚本放在同一个空目录里，执行 ./t16.sh
# 需要 top；第 8 部分画火焰图要 python3。数据全部虚构，数字每次运行都会有出入
export LC_ALL=C.UTF-8
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J="${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin"
cd "$(dirname "$0")" || exit 1
"$J/java" -version 2>&1 | head -1
echo "CPU 个数：$(nproc)"
mkdir -p out && "$J/javac" -d out DiagExp.java || exit 1
export JSTACK="$J/jstack"
begin() { # JVM 参数 模式 [参数]；等程序打印 READY
  local opt="$1"; shift; "$J/java" $opt -cp out DiagExp "$@" > "$1.log" 2>&1 &
  JP=$!; for i in $(seq 300); do grep -q "READY" "$1.log" && break; sleep 0.1; done; PID=$(grep -o 'pid=[0-9]*' "$1.log" | cut -d= -f2)
}
end() { kill -9 "$PID"; wait "$JP" 2>/dev/null; }
top2() { top -H -b -n 2 -d 3 -w 200 -p "$PID" | awk '/^top/{b=""}{b=b"\n"$0}END{print b}' | awk '/Cpu/ || /PID USER/ || ($9+0 > 1.5 && $1 ~ /^[0-9]+$/)' | cut -c1-110 | sed 's/^/    /'; }
appstack() { # 转储文件 线程名前缀：按"最靠上的一层业务代码"给线程分组
  awk -v p="^\"$2" '$0 ~ p { on=1; next } on && /^\tat / { f=$2; if (f !~ /^(java|jdk|sun)\./) { c[f]++; on=0 } } END { for (f in c) printf "    %3d 个线程停在 %s\n", c[f], f }' "$1" | sort -rn; }

echo; echo "#### 1) CPU 高：一条格式不对的数据"
begin "" regex
echo "  top -H："; top2
echo "  hotthreads.sh："; ./hotthreads.sh "$PID" 3 2
echo "  间隔 1 秒连抓 3 次，最忙线程里业务代码的那几层："
B=$(./hotthreads.sh "$PID" 1 1 | head -1 | grep -o 'parse-worker-[0-9]*')
for i in 1 2 3; do "$J/jstack" "$PID" | awk -v n="\"$B\"" 'index($0,n)==1{on=1;d=0;next} /^$/{on=0} on&&/^\tat /{d++; if($2 ~ /^DiagExp/ && !p){printf "    第 '$i' 次：共 %s 层，业务代码 %s\n", "'"$("$J/jstack" "$PID" | awk -v n="\"$B\"" 'index($0,n)==1{on=1;next} /^$/{on=0} on&&/^\tat /{c++} END{print c}')"'", $2; p=1}}'; sleep 1; done
end

echo "  几个正则表达式，输入都匹配不上（只有字母，没有后缀）："; "$J/java" -cp out DiagExp backtrack

echo; echo "#### 2) CPU 高：垃圾回收（-Xmx128m）"
begin "-Xmx128m -Xlog:gc:file=gc.txt" gc
echo "  top -H："; top2
echo "  jstat -gcutil，每秒一行："; "$J/jstat" -gcutil "$PID" 1000 4 | sed 's/^/    /'
echo "  GC 日志最后 2 行："; tail -2 gc.txt | sed 's/^/    /'
end

echo; echo "#### 3) CPU 高：线程切换"
begin "" switching
echo "  top -H："; top2
sw() { cat /proc/"$PID"/task/*/status | awk '/ctxt_switches/{s+=$2}END{print s}'; }; A=$(sw); sleep 2; echo "  全部线程每秒切换 $(( ($(sw) - A) / 2 )) 次"
end

echo; echo "#### 4) CPU 不高但很慢：数据库变慢"
begin "" dbslow; grep -v READY dbslow.log
echo "  top -H："; top2
for i in 1 2 3; do "$J/jstack" "$PID" > dbslow-$i.txt; echo "  第 $i 次转储："; appstack dbslow-$i.txt ingest-worker; [ $i = 3 ] || sleep 2; done
echo "  其中一个在等数据库的线程（两次转储里的 cpu= 与 elapsed=）："
W=$(awk '/^"ingest-worker/{n=$1} /Conn.query/{print n; exit}' dbslow-3.txt)
for i in 1 3; do grep -F "$W" dbslow-$i.txt | grep -o '^"[^"]*"\|cpu=[^ ]*\|elapsed=[^ ]*' | tr '\n' ' ' | sed 's/^/    /'; echo; done
awk -v n="$W" 'index($0,n)==1{on=1} /^$/{on=0} on' dbslow-3.txt | sed 's/^/    /'
echo "  用 JFR 录 12 秒："
"$J/jcmd" "$PID" JFR.start name=diag settings=profile > /dev/null; sleep 12; "$J/jcmd" "$PID" JFR.dump name=diag filename="$PWD/dbslow.jfr" > /dev/null
echo "    文件 $(( $(stat -c %s dbslow.jfr) / 1024 )) KB；jdk.SocketRead 事件 $("$J/jfr" print --events jdk.SocketRead dbslow.jfr | grep -c '^jdk.SocketRead') 个，第一个："
"$J/jfr" print --events jdk.SocketRead --stack-depth 12 dbslow.jfr | awk '/^jdk.SocketRead/{n++} n==1' | grep -v "sun.nio\|java.net" | sed 's/^/      /'
end

echo; echo "#### 5) CPU 不高但很慢：连接没有归还"
begin "" dbleak; grep -v READY dbleak.log
for i in 1 2; do "$J/jstack" "$PID" > dbleak-$i.txt; echo "  第 $i 次转储："; appstack dbleak-$i.txt ingest-worker; sleep 2; done
end

echo; echo "#### 6) 完全卡死：类的静态初始化互相等"
begin "" clinit; "$J/jstack" "$PID" > clinit.txt
awk '/^"recv-worker/{on=1} /^$/{if(on)print ""; on=0} on' clinit.txt | sed 's/^/    /'
echo "    jstack 输出里含 deadlock 字样的行数：$(grep -ci deadlock clinit.txt)"
kill -3 "$PID"; sleep 0.5; echo "    kill -3 之后，进程自己的标准输出里多了 $(grep -c '^"' clinit.log) 个线程的转储，进程还在：$(kill -0 "$PID" 2>/dev/null && echo 是 || echo 否)"
end

echo; echo "#### 7) 抓一次转储要停多久"
for N in 200 2000; do begin "-Xlog:safepoint:file=sp.txt" park $N; for i in 1 2 3; do "$J/jstack" "$PID" > park.txt; done; echo "  $N 个空闲线程：转储 $(( $(stat -c %s park.txt) / 1024 )) KB，3 次的停顿（毫秒）：$(grep -i 'PrintThreads' sp.txt | grep -o 'Total: *[0-9]*' | awk '{printf "%.1f ", $2/1e6}')"; end; done

echo; echo "#### 8) 火焰图：一段正常批处理的 CPU 花在哪里"
"$J/java" -XX:StartFlightRecording=filename=hot.jfr,settings=profile -cp out DiagExp hot 20 2>&1 | grep 每秒
"$J/jfr" print --json --stack-depth 64 --events jdk.ExecutionSample hot.jfr > hot.json && python3 flame.py hot.json flame.svg ingest-worker
echo "  把 toSql 里的 String.format 换成直接拼接，再跑一遍："; "$J/java" -cp out DiagExp hot 20 append | grep 每秒
echo "  对照，不开 JFR、不改代码："; "$J/java" -cp out DiagExp hot 20 | grep 每秒

echo; echo "#### 9) 不同版本转储里的线程号"
for V in 8 17 21 25; do JV="/usr/lib/jvm/java-$V-openjdk-amd64/bin"; [ -x "$JV/jstack" ] || continue
  cat > S.java <<'JAVA'
public class S { public static void main(String[] a) throws Exception { System.out.println("READY"); Thread.sleep(20000); } }
JAVA
  mkdir -p o$V; "$JV/javac" -d o$V S.java; "$JV/java" -cp o$V S > s.log 2>&1 & SP=$!; for i in $(seq 100); do grep -q READY s.log 2>/dev/null && break; sleep 0.1; done
  echo "  JDK $V：$("$JV/jstack" $SP | grep '^"main"' | cut -c1-120)"; kill $SP; wait $SP 2>/dev/null; : > s.log; done
echo; echo "完成"
