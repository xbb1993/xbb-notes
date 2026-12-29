import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicStampedReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * 专题 9 实验：不加锁怎样保证"读、改、写"不被插队（所有名称和数据均为虚构）。
 *
 *   java CasExp count <sync|atomic|casloop|adder> <线程数> [两次加一之间的工作量]
 *                                  几种计数器：吞吐、结果对不对、CAS 失败了多少次
 *   java CasExp lambda             updateAndGet 里的函数被执行了多少次
 *   java CasExp aba                ABA：CAS 比的是"值一样"，不是"没变过"
 *   java CasExp share <adjacent|padded|contended|objects|array-near|array-far|array-mid> [线程数]
 *                                  伪共享：两个线程各加各的计数器，只因为挨得近就互相拖慢
 *   java CasExp adder              LongAdder 内部有几个格子
 *
 * 可调：-Dseconds=运行秒数（count、share，默认 3）
 * contended 需要另一个文件 ContendedPair.java，编译和运行的写法见 t09.sh
 */
public class CasExp {
    static final sun.misc.Unsafe U;
    static {
        try { Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true); U = (sun.misc.Unsafe) f.get(null); }
        catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }
    static final int SECONDS = Integer.getInteger("seconds", 3);

    static long ctxSwitches() {                           // 本线程主动让出 CPU 的次数（挂起一次算一次）
        try { for (String l : Files.readAllLines(Path.of("/proc/thread-self/status"))) if (l.startsWith("voluntary_ctxt_switches")) return Long.parseLong(l.split("\\s+")[1]); }
        catch (Exception e) { }
        return -1;
    }
    static long burn(long x, int k) { for (int i = 0; i < k; i++) { x ^= x << 13; x ^= x >>> 7; x ^= x << 17; } return x; }
    static volatile long sink;

    // ---------------------------------------------------------------- count
    static long syncCount; static final Object LOCK = new Object();
    static final AtomicLong atomic = new AtomicLong();
    static final LongAdder adder = new LongAdder();

    static void count(String kind, int threads, int work) throws Exception {
        long[] ops = new long[threads], fails = new long[threads], sw = new long[threads];
        int mode = switch (kind) { case "sync" -> 0; case "atomic" -> 1; case "casloop" -> 2; case "adder" -> 3; default -> throw new IllegalArgumentException(kind); };
        long deadline = System.nanoTime() + SECONDS * 1_000_000_000L;
        Thread[] ts = new Thread[threads];
        for (int k = 0; k < threads; k++) {
            int id = k;
            ts[k] = new Thread(() -> {
                long n = 0, failed = 0, x = 88172645463325252L + id, s0 = ctxSwitches();
                while (System.nanoTime() < deadline) {
                    for (int rep = 0; rep < 64; rep++) {
                        if (work > 0) x = burn(x, work);                 // 两次加一之间做点别的事
                        if (mode == 0) { synchronized (LOCK) { syncCount++; } }
                        else if (mode == 1) atomic.incrementAndGet();
                        else if (mode == 2) {                             // 手写的"读、算、比较并交换，失败重来"
                            for (;;) {
                                long v = atomic.get();
                                if (atomic.compareAndSet(v, v + 1)) break;
                                failed++;
                            }
                        } else adder.increment();
                        n++;
                    }
                }
                ops[id] = n; fails[id] = failed; sw[id] = ctxSwitches() - s0; sink = x;
            }, "w" + k);
        }
        for (Thread t : ts) t.start();
        for (Thread t : ts) t.join();
        long total = 0, failed = 0, switches = 0, min = Long.MAX_VALUE, max = 0;
        for (int k = 0; k < threads; k++) { total += ops[k]; failed += fails[k]; switches += sw[k]; min = Math.min(min, ops[k]); max = Math.max(max, ops[k]); }
        long value = switch (kind) { case "sync" -> syncCount; case "adder" -> adder.sum(); default -> atomic.get(); };
        System.out.printf("%-7s %d 个线程，间隔工作量 %d：每秒 %,d 次；各线程 %,d～%,d 次；计数器的值%s；%s挂起 %,d 次%n",
                kind, threads, work, total / SECONDS, min, max, value == total ? "正确" : "不对（" + value + " 对 " + total + "）",
                mode == 2 ? String.format("CAS 失败 %,d 次（每成功 100 次失败 %.1f 次）；", failed, failed * 100.0 / total) : "", switches);
    }

    // ---------------------------------------------------------------- lambda
    static void lambda() throws Exception {
        int n = 5_000_000;
        AtomicLong value = new AtomicLong(); LongAdder calls = new LongAdder();
        Runnable r = () -> { for (int i = 0; i < n; i++) value.updateAndGet(x -> { calls.increment(); return x + 1; }); };
        Thread a = new Thread(r), b = new Thread(r);
        a.start(); b.start(); a.join(); b.join();
        System.out.printf("两个线程各调用 updateAndGet %,d 次：结果 %,d（正确），传进去的函数一共被执行了 %,d 次，多执行了 %,d 次%n",
                n, value.get(), calls.sum(), calls.sum() - 2L * n);
    }

    // ---------------------------------------------------------------- aba
    static final class Node { final String name; Node next; Node(String name) { this.name = name; } }
    static String show(Node top) { StringBuilder sb = new StringBuilder(); for (Node p = top; p != null; p = p.next) sb.append(sb.length() == 0 ? "" : " → ").append(p.name); return sb.length() == 0 ? "（空）" : sb.toString(); }

    static void aba() throws Exception {
        // 一个用 CAS 实现的栈，节点会被复用。初始：A → B → C（A 在栈顶）
        for (boolean stamped : new boolean[]{false, true}) {
            Node c = new Node("C"), b = new Node("B"), a = new Node("A"); a.next = b; b.next = c;
            AtomicReference<Node> top = new AtomicReference<>(a);
            AtomicStampedReference<Node> stop = new AtomicStampedReference<>(a, 0);
            CountDownLatch read = new CountDownLatch(1), resume = new CountDownLatch(1);
            String[] log = new String[1];
            Thread t1 = new Thread(() -> {                 // 线程甲：弹出栈顶
                try {
                    if (!stamped) {
                        Node old = top.get(), next = old.next;       // 读到栈顶 A，它的下一个是 B
                        read.countDown(); resume.await();            // 在这里被打断，线程乙趁机做了三件事
                        boolean ok = top.compareAndSet(old, next);   // 回来接着做：栈顶还是 A 吗？是，就换成 B
                        log[0] = "CAS(栈顶, A, B) " + (ok ? "成功" : "失败");
                    } else {
                        int[] stamp = new int[1];
                        Node old = stop.get(stamp), next = old.next;
                        read.countDown(); resume.await();
                        boolean ok = stop.compareAndSet(old, next, stamp[0], stamp[0] + 1);   // 连版本号一起比
                        log[0] = "带版本号的 CAS(栈顶, A, B) " + (ok ? "成功" : "失败");
                        if (!ok) { old = stop.get(stamp); stop.compareAndSet(old, old.next, stamp[0], stamp[0] + 1); log[0] += "，重读后弹出 " + old.name; }
                    }
                } catch (InterruptedException e) { }
            });
            t1.start(); read.await();
            // 线程乙（这里由主线程扮演）：弹出 A，弹出 B，再把 A 压回去（复用了同一个节点对象）
            if (!stamped) { top.set(b); top.set(c); a.next = c; top.set(a); }
            else { stop.set(b, 1); stop.set(c, 2); a.next = c; stop.set(a, 3); }
            String mid = show(stamped ? stop.getReference() : top.get());
            resume.countDown(); t1.join();
            System.out.printf("%s：乙弹出 A、B 又压回 A 之后，栈是 %s；甲继续，%s；最后栈是 %s（应该只剩 C）%n",
                    stamped ? "AtomicStampedReference" : "AtomicReference", mid, log[0], show(stamped ? stop.getReference() : top.get()));
        }
    }

    // ---------------------------------------------------------------- share
    /** 两个计数器，各归一个线程加 */
    public interface Pair { void incA(); void incB(); long a(); long b(); String where(); }

    static VarHandle vh(Class<?> c, String field) {
        try { return MethodHandles.privateLookupIn(c, MethodHandles.lookup()).findVarHandle(c, field, long.class); }
        catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }
    static long off(Class<?> c, String field) { try { return U.objectFieldOffset(c.getDeclaredField(field)); } catch (Exception e) { return -1; } }
    /** 一个引用在内存里存的 32 位数（压缩指针）。堆小于 4 GB 时它通常就是地址，更大的堆要再乘 8 */
    static long rawRef(Object o) { Object[] box = {o}; return U.getInt(box, (long) U.arrayBaseOffset(Object[].class)) & 0xFFFFFFFFL; }
    /** 两个对象的地址相差多少字节：先用两个紧挨着创建的 16 字节对象校准"要不要乘 8" */
    static long distance(Object x, Object y) {
        Object p = new Object(), q = new Object(); long unit = rawRef(q) - rawRef(p);
        long d = rawRef(y) - rawRef(x);
        return unit == 16 ? d : unit == 2 ? d * 8 : Long.MIN_VALUE;
    }

    /** 两个字段挨着放在同一个对象里 */
    static final class Adjacent implements Pair {
        volatile long a, b;
        static final VarHandle A = vh(Adjacent.class, "a"), B = vh(Adjacent.class, "b");
        public void incA() { A.getAndAdd(this, 1L); } public void incB() { B.getAndAdd(this, 1L); }
        public long a() { return a; } public long b() { return b; }
        public String where() { return "同一个对象里的两个字段，偏移量 " + off(Adjacent.class, "a") + " 和 " + off(Adjacent.class, "b"); }
    }
    /** 手工填充：父类的字段排在子类前面，中间隔 15 个 long（120 字节） */
    static class PadA { volatile long a; }
    static class PadMid extends PadA { long p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15; }
    static final class Padded extends PadMid implements Pair {
        volatile long b;
        static final VarHandle A = vh(PadA.class, "a"), B = vh(Padded.class, "b");
        public void incA() { A.getAndAdd(this, 1L); } public void incB() { B.getAndAdd(this, 1L); }
        public long a() { return a; } public long b() { return b; }
        public String where() { return "同一个对象里，中间手工垫了 15 个 long，偏移量 " + off(PadA.class, "a") + " 和 " + off(Padded.class, "b"); }
    }
    /** 两个各自独立的 AtomicLong 对象，一前一后创建 */
    static final class Objects2 implements Pair {
        final AtomicLong a = new AtomicLong(), b = new AtomicLong();
        public void incA() { a.incrementAndGet(); } public void incB() { b.incrementAndGet(); }
        public long a() { return a.get(); } public long b() { return b.get(); }
        public String where() { long d = distance(a, b); return "两个 AtomicLong 对象，一前一后创建，地址相差 " + (d == Long.MIN_VALUE ? "（没能算出来）" : d + " 字节"); }
    }
    /** 一个 long[] 里的两个格子：下标 i 和 j（数组的长度记在数组头里，和下标 0 挨着） */
    static final class Slots implements Pair {
        static final VarHandle E = MethodHandles.arrayElementVarHandle(long[].class);
        final long[] slots = new long[64]; final int i, j;
        Slots(int i, int j) { this.i = i; this.j = j; }
        public void incA() { E.getAndAdd(slots, i, 1L); } public void incB() { E.getAndAdd(slots, j, 1L); }
        public long a() { return (long) E.getVolatile(slots, i); } public long b() { return (long) E.getVolatile(slots, j); }
        public String where() { return "同一个 long[] 的下标 " + i + " 和 " + j + "，相隔 " + (j - i) * 8 + " 字节；下标 " + i + " 离数组开头 " + (16 + i * 8) + " 字节"; }
    }

    static void share(String kind, int threads) throws Exception {
        Pair p = switch (kind) {
            case "adjacent" -> new Adjacent();
            case "padded" -> new Padded();
            case "objects" -> new Objects2();
            case "array-near" -> new Slots(0, 1);       // 两个格子挨着
            case "array-far" -> new Slots(0, 16);       // 两个格子隔开了，但其中一个挨着数组头
            case "array-mid" -> new Slots(16, 32);      // 两个格子隔开，也都离开了数组头
            case "contended" -> (Pair) Class.forName("ContendedPair").getDeclaredConstructor().newInstance();
            default -> throw new IllegalArgumentException(kind);
        };
        long[] ops = new long[2];
        long deadline = System.nanoTime() + SECONDS * 1_000_000_000L;
        Thread ta = new Thread(() -> { long n = 0; while (System.nanoTime() < deadline) { for (int i = 0; i < 64; i++) p.incA(); n += 64; } ops[0] = n; });
        Thread tb = new Thread(() -> { long n = 0; while (System.nanoTime() < deadline) { for (int i = 0; i < 64; i++) p.incB(); n += 64; } ops[1] = n; });
        ta.start(); if (threads == 2) tb.start();
        ta.join(); if (threads == 2) tb.join();
        System.out.printf("%-11s %d 个线程：每秒合计 %,d 次（%s）；%s%n", kind, threads, (ops[0] + ops[1]) / SECONDS,
                p.a() == ops[0] && p.b() == ops[1] ? "两个计数器的值都正确" : "计数器的值不对", p.where());
    }

    // ---------------------------------------------------------------- adder
    static int cells(LongAdder a) throws Exception {       // 需要 --add-opens java.base/java.util.concurrent.atomic=ALL-UNNAMED
        Field f = Class.forName("java.util.concurrent.atomic.Striped64").getDeclaredField("cells"); f.setAccessible(true);
        Object cs = f.get(a); return cs == null ? 0 : java.lang.reflect.Array.getLength(cs);
    }
    static LongAdder kept;                                // 留住一个被两个线程用过的 LongAdder，供类直方图看它的格子
    static void adderInside() throws Exception {
        System.out.println("这台机器 JVM 看到的 CPU 个数：" + Runtime.getRuntime().availableProcessors());
        for (int threads : new int[]{1, 2, 4}) {
            LongAdder a = new LongAdder(); int n = 20_000_000;
            Thread[] ts = new Thread[threads];
            for (int k = 0; k < threads; k++) { ts[k] = new Thread(() -> { for (int i = 0; i < n; i++) a.increment(); }); ts[k].start(); }
            for (Thread t : ts) t.join();
            System.out.printf("  %d 个线程各加 %,d 次之后：sum() = %,d，内部的格子数 %d%s%n", threads, n, a.sum(), cells(a), cells(a) == 0 ? "（没有建过格子，一直只用 base）" : "");
            if (threads == 2) kept = a;
        }
        LongAdder[] many = new LongAdder[100_000];
        for (int i = 0; i < many.length; i++) { many[i] = new LongAdder(); many[i].increment(); }
        System.out.println("  另外建了 10 万个只被一个线程用过的 LongAdder，供类直方图观察每个占多少字节；READY pid=" + ProcessHandle.current().pid());
        Thread.sleep(Integer.getInteger("hold", 0) * 1000L);
        sink = many.length;
    }

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "count" -> count(a[1], Integer.parseInt(a[2]), a.length > 3 ? Integer.parseInt(a[3]) : 0);
            case "lambda" -> lambda();
            case "aba" -> aba();
            case "share" -> share(a[1], a.length > 2 ? Integer.parseInt(a[2]) : 2);
            case "adder" -> adderInside();
            default -> System.out.println("用法见文件头部注释");
        }
    }
}
