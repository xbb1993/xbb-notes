import java.lang.invoke.MethodHandles;
import java.lang.management.ManagementFactory;
import java.util.HashMap;
import java.util.Map;

/**
 * 专题 6（后半）：即时编译的几个小实验。
 * 用法：java JitExp <模式>
 *   warm       同一批读数反复处理，打印第 1、2、3……批各用了多久（从冷到热）
 *   poly <k>   同一处接口调用，实际出现 k 种实现类时，每次调用的开销
 *   deopt      先只用一种校验规则跑热，第 3000 批起出现第二种，看前后各批的耗时
 *   deadcode   一个“看起来没问题”的计时循环：结果不被使用和被使用的差别
 *   codecache <类的个数>   造出很多个各自都很热的方法，把代码缓存填满（配合 -XX:ReservedCodeCacheSize）
 */
public class JitExp {
    record Reading(String meter, long ts, double kwh) {}

    interface Rule { boolean ok(Reading r); }
    static final class RangeRule implements Rule { public boolean ok(Reading r) { return r.kwh() >= 0 && r.kwh() < 1e7; } }
    static final class TimeRule implements Rule { public boolean ok(Reading r) { return r.ts() > 0; } }
    static final class MeterRule implements Rule { public boolean ok(Reading r) { return r.meter().length() == 8; } }
    static final class ParityRule implements Rule { public boolean ok(Reading r) { return (r.ts() & 1) == 0 || r.kwh() >= 0; } }

    static String[] lines(int n) {
        String[] l = new String[n];
        for (int i = 0; i < n; i++) l[i] = "m" + (1_000_000 + i % 1000) + "," + (1_700_000_000L + i) + "," + (i % 977) + "." + (i % 10);
        return l;
    }

    static double parseKwh(String s, int from) {
        long whole = 0; int i = from;
        for (; i < s.length() && s.charAt(i) != '.'; i++) whole = whole * 10 + (s.charAt(i) - '0');
        double frac = 0, scale = 0.1;
        for (i++; i < s.length(); i++, scale /= 10) frac += (s.charAt(i) - '0') * scale;
        return whole + frac;
    }

    static Reading parse(String line) {
        int c1 = line.indexOf(','), c2 = line.indexOf(',', c1 + 1);
        return new Reading(line.substring(0, c1), Long.parseLong(line, c1 + 1, c2, 10), parseKwh(line, c2 + 1));
    }

    static final Map<String, Double> latest = new HashMap<>();

    /** 入库服务处理一批读数：解析、过一遍校验规则、按电表算增量 */
    static double process(String[] lines, Rule[] rules) {
        double sum = 0;
        for (String line : lines) {
            Reading r = parse(line);
            boolean ok = true;
            for (Rule rule : rules) ok &= rule.ok(r);
            if (ok) {
                Double prev = latest.put(r.meter(), r.kwh());
                if (prev != null) sum += r.kwh() - prev;
            }
        }
        return sum;
    }

    static volatile double sink;

    static void warm() {
        String[] lines = lines(2000);
        Rule[] rules = {new RangeRule()};
        int total = Integer.getInteger("batches", 20000);
        long first = 0, t00 = System.nanoTime();
        double min = 1e18;
        for (int b = 1; b <= total; b++) {
            long t = System.nanoTime();
            sink = process(lines, rules);
            double us = (System.nanoTime() - t) / 1e3;
            if (b == 1) { first = ManagementFactory.getRuntimeMXBean().getUptime(); }
            min = Math.min(min, us);
            if (b <= 5 || b == 10 || b == 20 || b == 50 || b == 100 || b == 200 || b == 500 || b == 1000 || b == 2000 || b == 5000 || b == 10000 || b == total)
                System.out.printf("第 %5d 批：%8.0f 微秒（累计 %5.2f 秒）%n", b, us, (System.nanoTime() - t00) / 1e9);
        }
        System.out.printf("最快的一批 %.0f 微秒；JVM 启动到第 1 批处理完 %d 毫秒%n", min, first);
    }

    static void poly(int k) {
        String[] lines = lines(2000);
        Reading[] rs = new Reading[lines.length];
        for (int i = 0; i < rs.length; i++) rs[i] = parse(lines[i]);
        Rule[] kinds = {new RangeRule(), new TimeRule(), new MeterRule(), new ParityRule()};
        Rule[] rules = new Rule[64];
        long x = 88172645463325252L;
        for (int i = 0; i < rules.length; i++) { x ^= x << 13; x ^= x >>> 7; x ^= x << 17; rules[i] = kinds[(int) ((x >>> 33) % k)]; }
        double best = 1e18;
        for (int round = 0; round < 12; round++) {
            long t = System.nanoTime(); int okCount = 0;
            for (int rep = 0; rep < 200; rep++)
                for (Reading r : rs)
                    for (Rule rule : rules) if (rule.ok(r)) okCount++;
            double ns = (System.nanoTime() - t) / (200.0 * rs.length * rules.length);
            sink = okCount;
            if (round >= 4) best = Math.min(best, ns);
        }
        System.out.printf("同一处调用出现 %d 种实现：每次调用 %.2f 纳秒%n", k, best);
    }

    static void deopt() {
        String[] lines = lines(2000);
        Rule[] one = {new RangeRule(), new RangeRule()};
        Rule[] two = {new RangeRule(), new TimeRule()};
        int switchAt = 3000, total = switchAt + 3000;
        System.out.printf("先只用一种规则跑 %d 批，第 %d 批起换成两种规则%n", switchAt - 1, switchAt);   // 顺便让格式化输出用到的类提前加载好
        double[] us = new double[total + 1];
        long switchUptime = 0;
        for (int b = 1; b <= total; b++) {
            if (b == switchAt) switchUptime = ManagementFactory.getRuntimeMXBean().getUptime();
            long t = System.nanoTime();
            sink = process(lines, b < switchAt ? one : two);
            us[b] = (System.nanoTime() - t) / 1e3;                       // 先记下来，跑完再打印，免得打印本身干扰
        }
        double before = 0; for (int b = switchAt - 500; b < switchAt; b++) before += us[b];
        System.out.printf("切换之前 500 批平均 %.0f 微秒；第 %d 批开始于 JVM 启动后 %d 毫秒%n", before / 500, switchAt, switchUptime);
        for (int b : new int[]{switchAt - 2, switchAt - 1, switchAt, switchAt + 1, switchAt + 2, switchAt + 3, switchAt + 5, switchAt + 10, switchAt + 20, switchAt + 50, switchAt + 100, switchAt + 500, total})
            System.out.printf("第 %d 批：%6.0f 微秒%s%n", b, us[b], b == switchAt ? "   ← 第二种规则第一次出现" : "");
    }

    /** 把一个电表序号搅成散列值：几次移位和乘法，没有任何副作用 */
    static long mix(long x) { x ^= x >>> 33; x *= 0xff51afd7ed558ccdL; x ^= x >>> 33; x *= 0xc4ceb9fe1a85ec53L; x ^= x >>> 33; return x; }

    static void deadcode() {
        int n = 200_000_000;
        for (int round = 0; round < 3; round++) {
            long t = System.nanoTime();
            for (int i = 0; i < n; i++) mix(i);                         // 结果没有被使用
            double unused = (System.nanoTime() - t) / (double) n;
            long acc = 0; t = System.nanoTime();
            for (int i = 0; i < n; i++) acc += mix(i);                  // 结果被用到
            double used = (System.nanoTime() - t) / (double) n;
            sink = acc;
            System.out.printf("第 %d 轮：不使用结果，每次 %.3f 纳秒；使用结果，每次 %.3f 纳秒%n", round + 1, unused, used);
        }
    }

    public interface Work { long run(long x); }

    public static class Template implements Work {
        public long run(long x) { long s = x; for (int i = 0; i < 200; i++) s = s * 31 + (s >>> 7) + i; return s; }
    }

    static void codecache(int n) throws Exception {
        byte[] bytes;
        try (var in = JitExp.class.getResourceAsStream("JitExp$Template.class")) { bytes = in.readAllBytes(); }
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        Work[] ws = new Work[n];
        for (int i = 0; i < n; i++) ws[i] = (Work) lookup.defineHiddenClass(bytes, true).lookupClass().getDeclaredConstructor().newInstance();
        int group = n / 10;
        System.out.println("造了 " + n + " 个类，每个类有一个自己的 run 方法；分 10 组，逐组把每个方法各调用 20000 次");
        for (int g = 0; g < 10; g++) {
            long t = System.nanoTime(); long acc = 0;
            for (int rep = 0; rep < 20000; rep++) for (int i = g * group; i < (g + 1) * group; i++) acc += ws[i].run(rep);
            double first = (System.nanoTime() - t) / (20000.0 * group);
            t = System.nanoTime();
            for (int rep = 0; rep < 2000; rep++) for (int i = g * group; i < (g + 1) * group; i++) acc += ws[i].run(rep);
            double again = (System.nanoTime() - t) / (2000.0 * group);
            sink = acc;
            System.out.printf("第 %2d 组：跑热之后每次调用 %7.1f 纳秒（跑热过程中平均 %7.1f 纳秒）%n", g + 1, again, first);
        }
        for (int round = 1; round <= 3; round++) {              // 最后让全部方法轮流被调用：它们同时都是热的
            long t = System.nanoTime(); long acc = 0;
            for (int rep = 0; rep < 3000; rep++) for (int i = 0; i < n; i++) acc += ws[i].run(rep);
            sink = acc;
            System.out.printf("全部 %d 个方法轮流调用，第 %d 遍：平均每次 %7.1f 纳秒%n", n, round, (System.nanoTime() - t) / (3000.0 * n));
        }
        if (Boolean.getBoolean("hold")) { System.out.println("READY pid=" + ProcessHandle.current().pid()); Thread.sleep(30_000); }
    }

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "warm" -> warm();
            case "poly" -> poly(Integer.parseInt(a[1]));
            case "deopt" -> deopt();
            case "deadcode" -> deadcode();
            case "codecache" -> codecache(Integer.parseInt(a[1]));
            default -> System.out.println("不认识的模式");
        }
    }
}
