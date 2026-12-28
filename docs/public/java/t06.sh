#!/bin/bash
# 专题 6 实验：类加载（顺序、加载器、同名不同类、依赖冲突、加载器泄漏）与即时编译（预热、内联、反优化、代码缓存）
# 用法：把本脚本和 ClassExp.java、JitExp.java，以及专题 1 的 AllocExp.java 放在同一目录，执行 ./t06.sh（OpenJDK 17，Linux，约 5 分钟）
export LC_ALL=C.UTF-8; unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS
J=${JDK17_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}/bin   # 指向 JDK 17 的安装目录
J21=${JDK21_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}/bin; J25=${JDK25_HOME:-/usr/lib/jvm/java-25-openjdk-amd64}/bin   # 可选：没有就跳过对应的部分
$J/java -version 2>&1 | head -1
mkdir -p out && $J/javac -nowarn -d out ClassExp.java JitExp.java AllocExp.java

# ---- 准备四个小 jar：编码库的两个版本、照 2.0 编译的上报程序、一个插件 ----
rm -rf cl && mkdir -p cl/v1/demo/codec cl/v2/demo/codec cl/app/demo/app cl/plugin/demo/plugin cl/lib
cat > cl/v1/demo/codec/Codec.java <<'JAVA'
package demo.codec;
/** 虚构的编码库，1.0 版：只有一个参数的 encode */
public class Codec {
    public static String encode(String s) { return "v1:" + s; }
    /** 仅供实验：把传进来的对象强制转换成 Codec */
    public static Codec asCodec(Object o) { return (Codec) o; }
}
JAVA
cat > cl/v2/demo/codec/Codec.java <<'JAVA'
package demo.codec;
/** 虚构的编码库，2.0 版：新增带压缩级别的 encode */
public class Codec {
    public static String encode(String s) { return encode(s, 1); }
    public static String encode(String s, int level) { return "v2(" + level + "):" + s; }
    public static Codec asCodec(Object o) { return (Codec) o; }
}
JAVA
cat > cl/app/demo/app/Uploader.java <<'JAVA'
package demo.app;
import demo.codec.Codec;
/** 虚构的上报程序：按 2.0 版的 Codec 编译 */
public class Uploader {
    public static void main(String[] a) {
        System.out.println("开始上报");
        System.out.println(Codec.encode("m1000001,42.5", 3));
        System.out.println("Codec 来自 " + Codec.class.getProtectionDomain().getCodeSource().getLocation());
    }
}
JAVA
cat > cl/plugin/demo/plugin/MeterRule.java <<'JAVA'
package demo.plugin;
/** 虚构的“校验规则插件”：每次热更新都用一个新的类加载器加载它 */
public class MeterRule {
    static final double[] LIMITS = new double[64];
    static { for (int i = 0; i < LIMITS.length; i++) LIMITS[i] = i * 12.5; }
    public boolean ok(String meter, double kwh) { return meter != null && kwh >= 0 && kwh < LIMITS[Math.abs(meter.hashCode()) % LIMITS.length] + 1e9; }
    public String name() { return "kwh-range"; }
    @Override public String toString() { return name() + "@" + Integer.toHexString(hashCode()); }
}
JAVA
mkdir -p cl/b1 cl/b2 cl/b3 cl/b4
$J/javac -nowarn -d cl/b1 cl/v1/demo/codec/Codec.java && $J/jar cf cl/lib/codec-1.0.jar -C cl/b1 .
$J/javac -nowarn -d cl/b2 cl/v2/demo/codec/Codec.java && $J/jar cf cl/lib/codec-2.0.jar -C cl/b2 .
$J/javac -nowarn -cp cl/lib/codec-2.0.jar -d cl/b3 cl/app/demo/app/Uploader.java && $J/jar cf cl/lib/uploader.jar -C cl/b3 .
$J/javac -nowarn -d cl/b4 cl/plugin/demo/plugin/MeterRule.java && $J/jar cf cl/lib/rule-plugin.jar -C cl/b4 .

echo "#### 1) 加载、初始化是懒的；初始化失败以后"
$J/java -Xlog:class+load=info,class+init=info:file=order.log -cp out ClassExp order
grep -E "ClassExp\\\$Config" order.log | head -4
echo "#### 2) 三个内置加载器"; $J/java -cp out ClassExp loaders
echo "#### 3) 同名不同类"; $J/java -cp out ClassExp identity cl/lib/codec-1.0.jar
echo "#### 4) 依赖冲突：类路径上的顺序"
L=cl/lib; echo "-- 2.0 在前"; $J/java -cp $L/uploader.jar:$L/codec-2.0.jar:$L/codec-1.0.jar demo.app.Uploader
echo "-- 1.0 在前"; $J/java -Xlog:class+load=info -cp $L/uploader.jar:$L/codec-1.0.jar:$L/codec-2.0.jar demo.app.Uploader 2>&1 | grep -E "demo\.codec|开始|NoSuchMethod"
echo "-- 都不在"; $J/java -cp $L/uploader.jar demo.app.Uploader 2>&1 | grep -E "Error|Caused"
echo "#### 5) 加载器泄漏与元空间（上限 48 MB，各热更新 20000 次）"
for m in ok leak; do echo "== $m"
  $J/java -Xmx256m -XX:MaxMetaspaceSize=48m -Xlog:gc:file=cl_$m.log -Xlog:class+unload=info:file=cl_unload_$m.log -cp out ClassExp leak $L/rule-plugin.jar $m 20000 2>&1 | grep -E "加载了 +(2000|6000|12000|20000) 次|OutOfMemoryError"
  echo "   因元空间触发的回收 $(grep -c 'Metadata GC' cl_$m.log) 次，卸载的类 $(grep -c 'unloading class' cl_unload_$m.log) 个"; done
echo "-- 留住 6000 个加载器时元空间的已用与已提交"
$J/java -Xmx256m -XX:MaxMetaspaceSize=48m -Dhold=true -cp out ClassExp leak $L/rule-plugin.jar leak 6000 > cl_hold.out 2>&1 & pid=$!
sleep 5; $J/jcmd $pid VM.metaspace | grep -E "Total Usage|Both:" | head -2; $J/jcmd $pid GC.class_histogram | grep -cE "demo.plugin.MeterRule" | sed 's/^/   类直方图里 demo.plugin.MeterRule 出现的行数：/'; kill $pid
$J/java -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E " (MetaspaceSize|MaxMetaspaceSize) "
echo "#### 6) 反射调用 20 次以后有没有生成新的类"
for v in "$J" "$J21"; do [ -x $v/java ] || continue; $v/java -version 2>&1 | head -1; $v/java -Xlog:class+load=info:file=refl.log -cp out ClassExp reflect > /dev/null; grep -oE "jdk.internal.reflect.(GeneratedMethodAccessor[0-9]+|DirectMethodHandleAccessor)" refl.log | sort -u; done

echo "#### 7) 从冷到热：默认、只解释、只用 C1、只用 C2"
W="-Xms512m -Xmx512m"
$J/java $W -cp out JitExp warm
$J/java $W -Xint -Dbatches=200 -cp out JitExp warm | grep -E "第 +(1|10|200) 批|最快"
$J/java $W -XX:TieredStopAtLevel=1 -cp out JitExp warm | grep -E "第 +(1|2|100|20000) 批|最快"
$J/java $W -XX:-TieredCompilation -cp out JitExp warm | grep -E "第 +(1|2|10|50|200|20000) 批|最快"
echo "-- 编译日志里与批处理有关的几行"; $J/java $W -XX:+PrintCompilation -Dbatches=3000 -cp out JitExp warm | grep -E "JitExp::(process|parseKwh) " | head -10
$J/java -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E " (Tier3InvocationThreshold|Tier4InvocationThreshold|MaxInlineSize|FreqInlineSize|MaxInlineLevel|TypeProfileWidth|ReservedCodeCacheSize|NonNMethodCodeHeapSize|ProfiledCodeHeapSize|NonProfiledCodeHeapSize|CICompilerCount) "
echo "#### 8) 关掉内联，逃逸分析跟着失效（用专题 1 的 AllocExp）"
for opt in "" "-XX:-Inline"; do echo "== ${opt:-默认}"; $J/java -Xms1g -Xmx1g $opt -cp out AllocExp ea | tail -1; done
echo "#### 9) 同一处接口调用出现 1 到 4 种实现"; for k in 1 2 3 4; do $J/java $W -cp out JitExp poly $k; done
echo "#### 10) 反优化"; $J/java $W -cp out JitExp deopt
$J/java $W -XX:+PrintCompilation -cp out JitExp deopt | grep -E "切换之前|JitExp::process" | tail -6
echo "#### 11) 结果不被使用的循环"; $J/java $W -cp out JitExp deadcode
echo "#### 12) 代码缓存放满"
for cc in 240m 4m; do echo "== -XX:ReservedCodeCacheSize=$cc"
  $J/java $W -XX:ReservedCodeCacheSize=$cc -Dhold=true -cp out JitExp codecache 4000 > cc.out 2>&1 & pid=$!
  while ! grep -q READY cc.out; do sleep 2; kill -0 $pid 2>/dev/null || break; done
  grep -E "全部|CodeCache is full" cc.out | sort -u | head -5; $J/jcmd $pid Compiler.codecache | grep -E "size=|compilation|stopped_count" | head -5; kill $pid; done

if [ -x $J25/java ]; then
  echo "#### 13) JDK 25 的 AOT 缓存"
  rm -rf aot && mkdir -p aot/classes && $J25/javac -nowarn -d aot/classes JitExp.java && $J25/jar cf aot/jitexp.jar -C aot/classes .
  ( cd aot; $J25/java $W -XX:AOTCacheOutput=app.aot -cp jitexp.jar JitExp warm 2>&1 | tail -2; ls -la app.aot | awk '{print "缓存文件 " $5 " 字节"}'
    for opt in "" "-XX:AOTCache=app.aot"; do echo "== ${opt:-不用缓存}"; for i in 1 2 3 4 5; do s=$(date +%s%N); $J25/java $W $opt -Dbatches=500 -cp jitexp.jar JitExp warm | grep -oE "JVM 启动到第 1 批处理完 [0-9]+ 毫秒" | tr '\n' ' '; e=$(date +%s%N); echo "；整个进程 $(( (e-s)/1000000 )) 毫秒"; done; done )
fi
