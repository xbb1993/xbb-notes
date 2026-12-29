import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * 专题 11 实验：HashMap 在多线程下会出什么事，ConcurrentHashMap 怎样避免（所有名称和数据均为虚构）。
 *
 *   java MapExp capacity                      初始容量怎么给才不会多扩容一次
 *   java MapExp race <plain|collide|mix|mix-chm> [轮数]  两个线程同时往一个 HashMap 里放不同的键；mix 是边放边删，mix-chm 换成 ConcurrentHashMap 作对照
 *   java MapExp compound                      "先查后写"丢更新、重复加载，以及原子方法
 *   java MapExp bench <hashmap|sync|chm> <线程数> <读的百分比>   三种 Map 的吞吐
 *   java MapExp resizelag <sync|chm>          一个线程不停插入（触发扩容）时，另一个线程的读最长被卡多久
 *   java MapExp bin                           computeIfAbsent 里做慢操作，会挡住谁
 *   java MapExp recursive                     在 computeIfAbsent 的函数里再改同一个 Map
 *   java MapExp tree                          大量键的哈希值相同时，查找要多久
 *   java MapExp lists                         ArrayList 与 LinkedList：遍历和在中间插入
 *
 * capacity 需要 --add-opens java.base/java.util=ALL-UNNAMED；可调：-Dseconds=运行秒数（bench，默认 3）
 */
public class MapExp {
    static final int SECONDS = Integer.getInteger("seconds", 3);
    static volatile long sink;
    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }

    // ---------------------------------------------------------------- capacity
    static int tableLength(HashMap<?, ?> m) throws Exception {
        Field f = HashMap.class.getDeclaredField("table"); f.setAccessible(true);
        Object[] t = (Object[]) f.get(m); return t == null ? 0 : t.length;
    }
    static void capacity() throws Exception {
        for (int cap : new int[]{0, 1000, 1334}) {
            HashMap<Integer, Integer> m = cap == 0 ? new HashMap<>() : new HashMap<>(cap);
            StringBuilder sb = new StringBuilder(); int last = 0;
            for (int i = 0; i < 1000; i++) { m.put(i, i); int len = tableLength(m); if (len != last) { sb.append(sb.length() == 0 ? "" : " → ").append(len); last = len; } }
            System.out.printf("  %-33s 放进 1000 个键的过程中，桶数组的长度：%s%n", cap == 0 ? "new HashMap<>()" : "new HashMap<>(" + cap + ")", sb);
        }
        Field cf = ConcurrentHashMap.class.getDeclaredField("table"); cf.setAccessible(true);
        for (int cap : new int[]{0, 1000}) {                  // 对照：ConcurrentHashMap 的构造参数是"打算放多少个键"
            ConcurrentHashMap<Integer, Integer> m = cap == 0 ? new ConcurrentHashMap<>() : new ConcurrentHashMap<>(cap);
            StringBuilder sb = new StringBuilder(); int last = 0;
            for (int i = 0; i < 1000; i++) { m.put(i, i); Object[] t = (Object[]) cf.get(m); int len = t == null ? 0 : t.length; if (len != last) { sb.append(sb.length() == 0 ? "" : " → ").append(len); last = len; } }
            System.out.printf("  %-33s 放进 1000 个键的过程中，桶数组的长度：%s%n", cap == 0 ? "new ConcurrentHashMap<>()" : "new ConcurrentHashMap<>(" + cap + ")", sb);
        }
        int n = 4_000_000;
        for (int round = 0; round < 2; round++) for (boolean presize : new boolean[]{false, true}) {
            long t0 = System.nanoTime();
            HashMap<Integer, Integer> m = presize ? new HashMap<>((int) (n / 0.75f) + 1) : new HashMap<>();
            for (int i = 0; i < n; i++) m.put(i, i);
            if (round == 1) System.out.printf("  放进 %,d 个键：%s用时 %.0f 毫秒%n", n, presize ? "预先给够容量，" : "默认容量，一路扩容，", (System.nanoTime() - t0) / 1e6);
            sink = m.size();
        }
    }

    // ---------------------------------------------------------------- race
    /** 哈希值故意只有 64 种的键：大量键挤在同一个桶里，桶会变成红黑树 */
    static final class Crowded implements Comparable<Crowded> {
        final int id; Crowded(int id) { this.id = id; }
        @Override public int hashCode() { return id & 63; }
        @Override public boolean equals(Object o) { return o instanceof Crowded c && c.id == id; }
        @Override public int compareTo(Crowded o) { return Integer.compare(id, o.id); }
    }
    /** 两个线程在同一批桶上随机地放和删：桶在链表和红黑树之间来回变，看会不会抛异常或卡死 */
    static void raceMix(int rounds, boolean concurrent) throws Exception {
        int hung = 0; Map<String, Integer> errors = new HashMap<>();
        for (int r = 0; r < rounds; r++) {
            Map<Object, Integer> map = concurrent ? new ConcurrentHashMap<>() : new HashMap<>(); String[] err = new String[2]; Thread[] ts = new Thread[2];
            for (int k = 0; k < 2; k++) {
                int id = k;
                ts[k] = new Thread(() -> {
                    long x = 88172645463325252L + id * 7919L + System.nanoTime();
                    try { for (int i = 0; i < 1_000_000; i++) { x ^= x << 13; x ^= x >>> 7; x ^= x << 17; Crowded key = new Crowded((int) ((x >>> 33) & 1023)); if ((x & 1) == 0) map.put(key, i); else map.remove(key); } }
                    catch (Throwable e) { err[id] = e.getClass().getSimpleName(); noteFirst(e); }
                }, "mixer-" + k);
                ts[k].setDaemon(true); ts[k].start();
            }
            boolean stuck = false;
            for (Thread t : ts) { t.join(5_000); if (t.isAlive()) stuck = true; }
            if (stuck) { hung++; if (hung == 1) for (Thread t : ts) if (t.isAlive()) { StackTraceElement[] st = t.getStackTrace(); System.out.printf("  第 %d 轮：线程 %s 5 秒后还没结束，状态 %s，停在 %s%n", r + 1, t.getName(), t.getState(), st.length > 0 ? st[0] : "?"); } }
            for (String e : err) if (e != null) errors.merge(e, 1, Integer::sum);
        }
        if (firstError != null) System.out.println("  第一个带调用栈的异常：" + firstError);
        System.out.printf("  %s：两个线程在 64 个桶上各做 100 万次随机的放和删，共 %d 轮：抛出的异常 %s；卡死 %d 轮%n", concurrent ? "ConcurrentHashMap" : "HashMap", rounds, errors.isEmpty() ? "无" : errors, hung);
    }
    static volatile String firstError;
    /** 记下第一个带调用栈的异常：信息的前半句，加最上面的两层调用（同一种异常抛多了，JVM 会省掉后面那些的调用栈） */
    static synchronized void noteFirst(Throwable e) {
        StackTraceElement[] st = e.getStackTrace();
        if (firstError != null || st.length < 2) return;
        String msg = String.valueOf(e.getMessage()); int cut = msg.indexOf(" (");
        firstError = e.getClass().getSimpleName() + "：" + (cut > 0 ? msg.substring(0, cut) : msg)
                + "\n      抛出位置 " + st[0].getClassName() + "." + st[0].getMethodName() + "(" + st[0].getFileName() + ":" + st[0].getLineNumber() + ")"
                + "，调用它的是 " + st[1].getMethodName() + "(" + st[1].getFileName() + ":" + st[1].getLineNumber() + ")";
    }
    static void race(String kind, int rounds) throws Exception {
        if (kind.startsWith("mix")) { raceMix(rounds, kind.equals("mix-chm")); return; }
        boolean collide = kind.equals("collide");
        int n = collide ? 20_000 : 500_000;                  // 每个线程放这么多个互不相同的键
        int lostRounds = 0, hung = 0; long minSize = Long.MAX_VALUE, maxSize = 0, minFound = Long.MAX_VALUE; Map<String, Integer> errors = new HashMap<>();
        for (int r = 0; r < rounds; r++) {
            Map<Object, Integer> map = new HashMap<>();
            CountDownLatch start = new CountDownLatch(1); String[] err = new String[2];
            Thread[] ts = new Thread[2];
            for (int k = 0; k < 2; k++) {
                int id = k;
                ts[k] = new Thread(() -> {
                    try { start.await(); for (int i = 0; i < n; i++) { int key = i * 2 + id; map.put(collide ? new Crowded(key) : (Object) key, key); } }
                    catch (Throwable e) { err[id] = e.getClass().getSimpleName(); }
                }, "putter-" + k);
                ts[k].setDaemon(true); ts[k].start();
            }
            start.countDown();
            boolean stuck = false;
            for (Thread t : ts) { t.join(15_000); if (t.isAlive()) stuck = true; }
            if (stuck) {
                hung++;
                if (hung == 1) for (Thread t : ts) if (t.isAlive()) { StackTraceElement[] st = t.getStackTrace(); System.out.printf("  第 %d 轮：线程 %s 15 秒后还没结束，状态 %s，停在 %s%n", r + 1, t.getName(), t.getState(), st.length > 0 ? st[0] : "?"); }
                continue;                                    // 这个 Map 已经坏了，不再检查它
            }
            for (String e : err) if (e != null) errors.merge(e, 1, Integer::sum);
            long[] foundBox = {0}; String[] checkErr = new String[1];
            Thread checker = new Thread(() -> {
                try { long f = 0; for (int key = 0; key < 2 * n; key++) if (map.get(collide ? new Crowded(key) : (Object) key) != null) f++; foundBox[0] = f; }
                catch (Throwable e) { checkErr[0] = e.getClass().getSimpleName(); foundBox[0] = -1; }
            });
            checker.setDaemon(true); checker.start(); checker.join(15_000);
            if (checker.isAlive()) { hung++; errors.merge("检查时卡死", 1, Integer::sum); continue; }
            if (checkErr[0] != null) errors.merge("检查时 " + checkErr[0], 1, Integer::sum);
            long found = foundBox[0];
            int size = map.size();
            minSize = Math.min(minSize, size); maxSize = Math.max(maxSize, size); if (found >= 0) minFound = Math.min(minFound, found);
            if (found != 2L * n || size != 2 * n) lostRounds++;
        }
        System.out.printf("  %s：两个线程各放 %,d 个不同的键，共 %d 轮：%d 轮结果不对；size() 在 %,d～%,d 之间（应为 %,d）；最少的一轮只找得回 %,d 个键；抛出的异常 %s；卡死 %d 轮%n",
                collide ? "键大量冲突（桶是红黑树）" : "普通的键", n, rounds, lostRounds, minSize, maxSize, 2 * n, minFound, errors.isEmpty() ? "无" : errors, hung);
    }

    // ---------------------------------------------------------------- compound
    static void compound() throws Exception {
        int n = 2_000_000; String[] meters = new String[16]; for (int i = 0; i < 16; i++) meters[i] = "m" + (1000001 + i);
        // 一、按电表统计条数：三种写法
        for (String kind : new String[]{"get 再 put", "merge", "computeIfAbsent + LongAdder"}) {
            ConcurrentHashMap<String, Long> counts = new ConcurrentHashMap<>(); ConcurrentHashMap<String, LongAdder> adders = new ConcurrentHashMap<>();
            int mode = kind.startsWith("get") ? 0 : kind.equals("merge") ? 1 : 2;
            Runnable r = () -> {
                long x = Thread.currentThread().getId() * 7919L + 88172645463325252L;
                for (int i = 0; i < n; i++) {
                    x ^= x << 13; x ^= x >>> 7; x ^= x << 17; String m = meters[(int) (x >>> 60)];
                    if (mode == 0) { Long v = counts.get(m); counts.put(m, v == null ? 1L : v + 1); }     // 先查后写：两步之间别人可以插进来
                    else if (mode == 1) counts.merge(m, 1L, Long::sum);                                // 一步完成"没有就放 1，有就加 1"
                    else adders.computeIfAbsent(m, k -> new LongAdder()).increment();
                }
            };
            Thread a = new Thread(r), b = new Thread(r); long t0 = System.nanoTime();
            a.start(); b.start(); a.join(); b.join();
            long total = 0; for (long v : counts.values()) total += v; for (LongAdder v : adders.values()) total += v.sum();
            System.out.printf("  %-28s 两个线程各记 %,d 条：各表条数之和 %,d（少了 %,d），用时 %.2f 秒%n", kind, n, total, 2L * n - total, (System.nanoTime() - t0) / 1e9);
        }
        // 二、"没有就加载"：两个线程同时要同一批键，加载函数被执行了几次
        int keys = 20_000;
        for (boolean atomic : new boolean[]{false, true}) {
            ConcurrentHashMap<Integer, String> cache = new ConcurrentHashMap<>(); AtomicInteger loads = new AtomicInteger();
            CountDownLatch start = new CountDownLatch(1);
            Runnable r = () -> {
                try { start.await(); } catch (InterruptedException e) { return; }
                for (int k = 0; k < keys; k++) {
                    if (atomic) cache.computeIfAbsent(k, key -> { loads.incrementAndGet(); return "tariff-" + key; });
                    else if (!cache.containsKey(k)) { loads.incrementAndGet(); cache.put(k, "tariff-" + k); }     // 先查、没有再加载
                }
            };
            Thread a = new Thread(r), b = new Thread(r); a.start(); b.start(); start.countDown(); a.join(); b.join();
            System.out.printf("  %-28s 两个线程都要 %,d 个键：加载函数执行了 %,d 次（多了 %,d 次）%n", atomic ? "computeIfAbsent" : "containsKey 再 put", keys, loads.get(), loads.get() - keys);
        }
    }

    // ---------------------------------------------------------------- bench
    static void bench(String kind, int threads, int readPct) throws Exception {
        int keys = 100_000; String[] ids = new String[keys]; for (int i = 0; i < keys; i++) ids[i] = "m" + (1000000 + i);
        Map<String, Long> map = switch (kind) { case "hashmap" -> new HashMap<>(); case "sync" -> Collections.synchronizedMap(new HashMap<>()); case "chm" -> new ConcurrentHashMap<>(); default -> throw new IllegalArgumentException(kind); };
        for (String id : ids) map.put(id, 0L);
        long[] ops = new long[threads]; long deadline = System.nanoTime() + SECONDS * 1_000_000_000L;
        Thread[] ts = new Thread[threads];
        for (int k = 0; k < threads; k++) {
            int tid = k;
            ts[k] = new Thread(() -> {
                long x = 88172645463325252L + tid * 7919L, n = 0, acc = 0; Long one = 1L;
                while (System.nanoTime() < deadline) {
                    for (int rep = 0; rep < 16; rep++) {
                        x ^= x << 13; x ^= x >>> 7; x ^= x << 17;
                        String id = ids[(int) ((x >>> 33) % keys)];
                        if ((int) ((x >>> 8) % 100) < readPct) { Long v = map.get(id); acc += v == null ? 0 : v; }
                        else map.put(id, one);                // 覆盖已有的键，不改变键的个数
                        n++;
                    }
                }
                ops[tid] = n; sink = acc;
            });
        }
        for (Thread t : ts) t.start();
        for (Thread t : ts) t.join();
        long total = 0; for (long o : ops) total += o;
        System.out.printf("%-8s %d 个线程，读占 %d%%：每秒 %,d 次%n", kind, threads, readPct, total / SECONDS);
    }

    // ---------------------------------------------------------------- resizelag
    static void resizelag(String kind) throws Exception {
        int n = 6_000_000;
        Map<Integer, Integer> map = kind.equals("sync") ? Collections.synchronizedMap(new HashMap<>()) : new ConcurrentHashMap<>();
        for (int i = 0; i < 1000; i++) map.put(-i - 1, i);    // 读线程要读的 1000 个键，先放好
        long[] reader = new long[4]; long[] writer = new long[2]; java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
        Thread r = new Thread(() -> {
            long max = 0, over1 = 0, over10 = 0, n2 = 0; int i = 0;
            while (!done.get()) {
                long t0 = System.nanoTime(); Integer v = map.get(-(i++ % 1000) - 1); long d = System.nanoTime() - t0;
                if (v == null) throw new IllegalStateException();
                if (d > max) max = d; if (d > 1_000_000) over1++; if (d > 10_000_000) over10++; n2++;
            }
            reader[0] = max; reader[1] = over1; reader[2] = over10; reader[3] = n2;
        }, "reader");
        Thread w = new Thread(() -> {
            long max = 0, t00 = System.nanoTime();
            for (int i = 0; i < n; i++) { long t0 = System.nanoTime(); map.put(i, i); long d = System.nanoTime() - t0; if (d > max) max = d; }
            writer[0] = max; writer[1] = System.nanoTime() - t00; done.set(true);
        }, "writer");
        r.start(); w.start(); w.join(); r.join();
        System.out.printf("  %-26s 写线程放进 %,d 个新键用了 %.1f 秒，最长的一次 put %.1f 毫秒；读线程同时读了 %,d 次，最长的一次 get %.2f 毫秒，超过 1 毫秒的 %,d 次，超过 10 毫秒的 %,d 次%n",
                kind.equals("sync") ? "synchronizedMap(HashMap)" : "ConcurrentHashMap", n, writer[1] / 1e9, writer[0] / 1e6, reader[3], reader[0] / 1e6, reader[1], reader[2]);
    }

    // ---------------------------------------------------------------- bin
    static void bin() throws Exception {
        // "AaAa" 和 "BBBB" 的 hashCode 相同，必然落在同一个桶；"m1000001" 在别的桶
        System.out.printf("  \"AaAa\".hashCode() = %d，\"BBBB\".hashCode() = %d%n", "AaAa".hashCode(), "BBBB".hashCode());
        ConcurrentHashMap<String, String> map = new ConcurrentHashMap<>(); map.put("BBBB", "old"); map.put("m1000001", "old");
        CountDownLatch inside = new CountDownLatch(1);
        Thread slow = new Thread(() -> map.computeIfAbsent("AaAa", k -> { inside.countDown(); sleep(500); return "loaded"; }), "slow-loader");
        slow.start(); inside.await();                        // 加载函数正在执行（要 500 毫秒）
        String[] what = {"读同一个桶里的另一个键 get(\"BBBB\")", "写同一个桶里的另一个键 put(\"BBBB\")", "写别的桶里的键 put(\"m1000001\")", "读正在加载的键 get(\"AaAa\")"};
        Runnable[] ops = {() -> map.get("BBBB"), () -> map.put("BBBB", "new"), () -> map.put("m1000001", "new"), () -> map.get("AaAa")};
        Thread[] ts = new Thread[4]; double[] took = new double[4]; Object[] res = new Object[4];
        for (int i = 0; i < 4; i++) { int id = i; ts[i] = new Thread(() -> { long t0 = System.nanoTime(); ops[id].run(); took[id] = (System.nanoTime() - t0) / 1e6; }); }
        for (int i : new int[]{0, 2, 3, 1}) { ts[i].start(); }
        sleep(200);                                          // 加载函数还要再执行约 300 毫秒，看一眼被挡住的那个 put
        StackTraceElement[] st = ts[1].getStackTrace(); String at = "?";
        for (StackTraceElement e : st) if (e.getClassName().endsWith("ConcurrentHashMap")) { at = e.getClassName() + "." + e.getMethodName(); break; }
        String blockedLine = "  这期间 put(\"BBBB\") 的线程状态是 " + ts[1].getState() + "，停在 " + at;
        for (Thread t : ts) t.join(); slow.join();
        for (int i = 0; i < 4; i++) System.out.printf("  加载函数执行期间，%-40s 用了 %.1f 毫秒%n", what[i], took[i]);
        System.out.println(blockedLine);
    }

    // ---------------------------------------------------------------- recursive
    static void recursive() throws Exception {
        String[][] cases = {{"m1000001", "m1000001"}, {"AaAa", "BBBB"}, {"m1000001", "m1000002"}};
        String[] what = {"函数里再对同一个键 computeIfAbsent", "函数里对同一个桶的另一个键 computeIfAbsent", "函数里对别的桶的键 computeIfAbsent"};
        for (int i = 0; i < cases.length; i++) {
            String outer = cases[i][0], inner = cases[i][1]; String[] result = new String[1];
            Thread t = new Thread(() -> {
                ConcurrentHashMap<String, Integer> map = new ConcurrentHashMap<>();
                try { map.computeIfAbsent(outer, k -> map.computeIfAbsent(inner, k2 -> 1) + 1); result[0] = "正常返回，Map 里是 " + map; }
                catch (Throwable e) { result[0] = "抛出 " + e.getClass().getSimpleName() + "：" + e.getMessage(); }
            });
            t.setDaemon(true); t.start(); t.join(5000);
            System.out.printf("  %-44s %s%n", what[i], t.isAlive() ? "5 秒后还没返回（卡住了）" : result[0]);
        }
    }

    // ---------------------------------------------------------------- tree
    static final class SameHash { final int id; SameHash(int id) { this.id = id; } @Override public int hashCode() { return 42; } @Override public boolean equals(Object o) { return o instanceof SameHash s && s.id == id; } }
    static final class SameHashOrdered implements Comparable<SameHashOrdered> { final int id; SameHashOrdered(int id) { this.id = id; } @Override public int hashCode() { return 42; } @Override public boolean equals(Object o) { return o instanceof SameHashOrdered s && s.id == id; } @Override public int compareTo(SameHashOrdered o) { return Integer.compare(id, o.id); } }
    static void tree() {
        int n = 20_000, lookups = 20_000;
        for (String kind : new String[]{"哈希值各不相同（Integer）", "哈希值全相同，键可比较大小", "哈希值全相同，键不可比较"}) {
            HashMap<Object, Integer> m = new HashMap<>(); Object[] keys = new Object[n];
            for (int i = 0; i < n; i++) { keys[i] = kind.startsWith("哈希值各") ? (Object) i : kind.contains("可比较大小") ? new SameHashOrdered(i) : new SameHash(i); }
            long t0 = System.nanoTime(); for (int i = 0; i < n; i++) m.put(keys[i], i); double put = (System.nanoTime() - t0) / 1e3 / n;
            long acc = 0; double best = Double.MAX_VALUE;
            for (int round = 0; round < 3; round++) {
                t0 = System.nanoTime();
                for (int i = 0; i < lookups; i++) { Object probe = kind.startsWith("哈希值各") ? (Object) i : kind.contains("可比较大小") ? new SameHashOrdered(i) : new SameHash(i); acc += m.get(probe); }
                best = Math.min(best, (System.nanoTime() - t0) / 1e3 / lookups);
            }
            sink = acc;
            System.out.printf("  %-28s %,d 个键：放入平均 %.2f 微秒/个，查找平均 %.2f 微秒/次%n", kind, n, put, best);
        }
    }

    // ---------------------------------------------------------------- lists
    static void lists() {
        int n = 1_000_000;
        for (int round = 0; round < 2; round++) for (boolean linked : new boolean[]{false, true}) {
            List<Integer> list = linked ? new LinkedList<>() : new ArrayList<>();
            long t0 = System.nanoTime(); for (int i = 0; i < n; i++) list.add(i); double add = (System.nanoTime() - t0) / 1e6;
            t0 = System.nanoTime(); long sum = 0; for (int v : list) sum += v; double iter = (System.nanoTime() - t0) / 1e6;
            t0 = System.nanoTime(); for (int i = 0; i < 1000; i++) list.add(list.size() / 2, i); double mid = (System.nanoTime() - t0) / 1e6;
            sink = sum;
            if (round == 1) System.out.printf("  %-10s 尾部追加 %,d 个 %.0f 毫秒；遍历求和 %.1f 毫秒；在正中间插入 1000 次 %.0f 毫秒%n", linked ? "LinkedList" : "ArrayList", n, add, iter, mid);
        }
    }

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "capacity" -> capacity();
            case "race" -> race(a[1], a.length > 2 ? Integer.parseInt(a[2]) : 10);
            case "compound" -> compound();
            case "bench" -> bench(a[1], Integer.parseInt(a[2]), Integer.parseInt(a[3]));
            case "resizelag" -> resizelag(a[1]);
            case "bin" -> bin();
            case "recursive" -> recursive();
            case "tree" -> tree();
            case "lists" -> lists();
            default -> System.out.println("用法见文件头部注释");
        }
        System.exit(0);
    }
}
