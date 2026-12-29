import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

/**
 * 专题 8 实验：synchronized 在对象头里留下什么、无竞争和有竞争时各要多少代价（所有名称和数据均为虚构）。
 *
 *   java SyncExp header                 对象头在各种加锁状态下的值
 *   java SyncExp cost                   单线程：不加锁、加锁、锁一个已经膨胀的对象、锁一个不会被别人看到的对象
 *   java SyncExp contend <线程数> <锁内工作量> <锁外工作量>   多个线程抢同一把锁
 *   java SyncExp stripe <global|meter|own|own-mixed>  更新各块电表的状态：一把大锁、每块表一把锁、每个线程只管自己的表
 *   java SyncExp dump                   摆一个现场供线程转储和 JFR 观察（持锁、等锁、wait）
 *   java SyncExp notify                 notify 之后，等待的线程什么时候才真正继续
 *   java SyncExp interrupt              等锁的线程能不能被中断
 */
public class SyncExp {
    static final sun.misc.Unsafe U;
    static {
        try { Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true); U = (sun.misc.Unsafe) f.get(null); }
        catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }
    /** 对象头的第一个 8 字节（HotSpot 叫 mark word），以及它最低两位的含义 */
    static String mark(Object o) {
        long m = U.getLong(o, 0L);
        String kind = switch ((int) (m & 3)) { case 1 -> "01 未锁定"; case 0 -> "00 已锁定（没有膨胀）"; case 2 -> "10 已膨胀，指向 Monitor"; default -> "11"; };
        return String.format("0x%016x  最低两位 %s", m, kind);
    }
    static void show(String what, Object o) { System.out.printf("  %-44s %s%n", what, mark(o)); }
    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }

    // ---------------------------------------------------------------- header
    static void header() throws Exception {
        System.out.println("一、没有竞争");
        Object a = new Object();
        show("刚创建", a);
        synchronized (a) { show("在同步块里", a); synchronized (a) { show("同一个线程再进一层", a); } }
        show("出了同步块", a);
        System.out.printf("  %-44s 0x%08x%n", "调用 identityHashCode 得到", System.identityHashCode(a));
        show("算过哈希码之后", a);
        synchronized (a) { show("再进同步块", a); }
        show("再出来", a);

        System.out.println("二、持锁时第一次算哈希码");
        Object b = new Object();
        synchronized (b) { show("在同步块里，还没算过哈希码", b); System.identityHashCode(b); show("在同步块里算了哈希码之后", b); }
        show("出了同步块", b);

        System.out.println("三、调用 wait");
        Object c = new Object();
        synchronized (c) { show("在同步块里", c); c.wait(10); show("wait(10) 返回之后", c); }
        show("出了同步块", c);

        System.out.println("四、两个线程抢");
        Object d = new Object();
        CountDownLatch held = new CountDownLatch(1);
        Thread other = new Thread(() -> { synchronized (d) { held.countDown(); sleep(300); } }, "other");
        other.start(); held.await();
        show("另一个线程持有，还没有人来抢", d);
        Thread me = new Thread(() -> { synchronized (d) { } }, "contender");
        me.start(); sleep(100);
        show("第二个线程来抢，被挡住了（" + me.getState() + "）", d);
        other.join(); me.join();
        show("两个线程都离开之后", d);
        int watch = Integer.getInteger("watch", 0);
        if (watch > 0) {                       // 没有人再用这把锁，看 Monitor 什么时候被收回
            long t0 = System.nanoTime();
            while ((U.getLong(d, 0L) & 3) == 2 && (System.nanoTime() - t0) < watch * 1_000_000_000L) sleep(100);
            show(String.format("过了 %.1f 秒", (System.nanoTime() - t0) / 1e9), d);
        }
    }

    // ---------------------------------------------------------------- cost
    static long counter; static final Object LOCK = new Object(); static volatile long sink;
    static final Object FAT = new Object();              // cost() 开头会让它的锁膨胀，之后一直只有一个线程用它

    static long plainLoop(int n)  { long c = 0; for (int i = 0; i < n; i++) { counter += i & 3; } return counter; }
    static long lockedLoop(int n) { for (int i = 0; i < n; i++) { synchronized (LOCK) { counter += i & 3; } } return counter; }
    static long fatLoop(int n)    { for (int i = 0; i < n; i++) { synchronized (FAT) { counter += i & 3; } } return counter; }
    static long localLockLoop(int n) {                   // 每一圈锁一个新建的、别人看不到的对象
        long c = 0;
        for (int i = 0; i < n; i++) { Object mine = new Object(); synchronized (mine) { c += i & 3; } }
        return c;
    }
    static void cost() throws Exception {
        int n = Integer.getInteger("n", 100_000_000);
        synchronized (FAT) { FAT.wait(1); }              // 调用一次 wait，FAT 的锁就膨胀了
        for (int round = 1; round <= 3; round++) {
            long t = System.nanoTime(); sink = plainLoop(n); double a = (System.nanoTime() - t) / (double) n;
            t = System.nanoTime(); sink = lockedLoop(n); double b = (System.nanoTime() - t) / (double) n;
            t = System.nanoTime(); sink = fatLoop(n); double f = (System.nanoTime() - t) / (double) n;
            t = System.nanoTime(); sink = localLockLoop(n); double c = (System.nanoTime() - t) / (double) n;
            System.out.printf("第 %d 轮（纳秒/圈）：不加锁 %.2f，锁一个共享对象 %.2f，锁一个已经膨胀的共享对象 %.2f，锁一个刚创建的局部对象 %.2f%n", round, a, b, f, c);
        }
        System.out.println("结束时两个共享对象的对象头：没膨胀的 " + mark(LOCK) + "；膨胀过的 " + mark(FAT));
    }

    // ---------------------------------------------------------------- contend
    static long ctxSwitches() {                           // 本线程主动让出 CPU 的次数（挂起一次算一次）
        try { for (String l : Files.readAllLines(Path.of("/proc/thread-self/status"))) if (l.startsWith("voluntary_ctxt_switches")) return Long.parseLong(l.split("\\s+")[1]); }
        catch (Exception e) { }
        return -1;
    }
    static long burn(long x, int k) { for (int i = 0; i < k; i++) { x ^= x << 13; x ^= x >>> 7; x ^= x << 17; } return x; }

    static void contend(int threads, int inside, int outside) throws Exception {
        int seconds = Integer.getInteger("seconds", 5);
        long[] ops = new long[threads], sw = new long[threads];
        long[] shared = {0};
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        Thread[] ts = new Thread[threads];
        var bean = java.lang.management.ManagementFactory.getThreadMXBean();
        long[] cpu = new long[threads], usr = new long[threads];
        for (int k = 0; k < threads; k++) {
            int id = k;
            ts[k] = new Thread(() -> {
                long x = 88172645463325252L + id, n = 0, s0 = ctxSwitches();
                while (System.nanoTime() < deadline) {
                    for (int rep = 0; rep < 64; rep++) {
                        x = burn(x, outside);                              // 锁外的工作
                        synchronized (LOCK) { shared[0] += burn(x, inside) & 1; }   // 锁内的工作
                        n++;
                    }
                }
                ops[id] = n; sw[id] = ctxSwitches() - s0;
                cpu[id] = bean.getCurrentThreadCpuTime(); usr[id] = bean.getCurrentThreadUserTime();
            }, "w" + k);
        }
        for (Thread t : ts) t.start();
        for (Thread t : ts) t.join();
        long total = 0, switches = 0, c = 0, u = 0; long min = Long.MAX_VALUE, max = 0;
        for (int k = 0; k < threads; k++) { total += ops[k]; switches += sw[k]; c += cpu[k]; u += usr[k]; min = Math.min(min, ops[k]); max = Math.max(max, ops[k]); }
        System.out.printf("%d 个线程，锁内 %d、锁外 %d：每秒 %,d 次；每个线程做了 %,d～%,d 次；挂起 %,d 次（每千次操作 %.1f 次）；CPU 用户态 %.1f 秒、内核态 %.1f 秒%n",
                threads, inside, outside, total / seconds, min, max, switches, switches * 1000.0 / total, u / 1e9, (c - u) / 1e9);
    }

    // ---------------------------------------------------------------- stripe
    static final class MeterState { long count; double totalKwh; long lastTs; }

    static void stripe(String kind) throws Exception {
        int meters = 1024, threads = Integer.getInteger("threads", 2), seconds = Integer.getInteger("seconds", 5);
        MeterState[] states = new MeterState[meters];
        for (int i = 0; i < meters; i++) states[i] = new MeterState();
        boolean global = kind.equals("global"), own = kind.equals("own"), mixed = kind.equals("own-mixed");
        long[] ops = new long[threads];
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        Thread[] ts = new Thread[threads];
        for (int k = 0; k < threads; k++) {
            int id = k;
            ts[k] = new Thread(() -> {
                long x = 88172645463325252L + id * 7919L, n = 0;
                while (System.nanoTime() < deadline) {
                    for (int rep = 0; rep < 64; rep++) {
                        x ^= x << 13; x ^= x >>> 7; x ^= x << 17;
                        int m = (int) ((x >>> 33) % meters);                       // 这条读数属于哪块表
                        if (own) m = m % (meters / threads) + id * (meters / threads);      // own：每个线程只处理分给自己的那一段表
                        else if (mixed) m = m / threads * threads + id;                       // own-mixed：也是各管各的，但两个线程的表交错排列
                        MeterState st = states[m];
                        double kwh = (x & 0xFFFF) / 10.0;
                        synchronized (global ? LOCK : st) {                       // 一把大锁，或者这块表自己的锁
                            st.count++; st.totalKwh += kwh; st.lastTs = burn(x, 20);  // 更新这块表的状态（带一点计算）
                        }
                        n++;
                    }
                }
                ops[id] = n;
            });
        }
        for (Thread t : ts) t.start();
        for (Thread t : ts) t.join();
        long total = 0, check = 0; for (long o : ops) total += o; for (MeterState s : states) check += s.count;
        System.out.printf("%s，%d 个线程：每秒更新 %,d 条；各表计数之和 %,d，实际更新 %,d（%s）%n",
                global ? "一把大锁" : own ? "每表一把锁，且每个线程只管自己的那一段表" : mixed ? "每表一把锁，各管各的表，但表交错排列" : "每表一把锁", threads, total / seconds, check, total, check == total ? "一致" : "不一致");
    }

    // ---------------------------------------------------------------- dump
    static final class TableLock { }                      // 给锁对象单独定义一个类：转储里能看到类名，一眼认出是哪把锁
    static final class PendingQueue { }
    static final Object TABLE_LOCK = new TableLock();     // 虚构的"电表状态表"的锁
    static final Object QUEUE = new PendingQueue();       // 虚构的"待处理队列"
    static void dump() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        new Thread(() -> { synchronized (TABLE_LOCK) { held.countDown(); sleep(4000); } }, "flush-holder").start();   // 持锁 4 秒
        held.await();
        for (int i = 1; i <= 2; i++) new Thread(() -> { synchronized (TABLE_LOCK) { sleep(10); } }, "update-waiter-" + i).start();   // 等这把锁
        Thread consumer = new Thread(() -> { synchronized (QUEUE) { try { QUEUE.wait(); } catch (InterruptedException e) { } } }, "queue-consumer");   // 等通知
        consumer.setDaemon(true); consumer.start();
        System.out.println("READY pid=" + ProcessHandle.current().pid());
        sleep(Integer.getInteger("hold", 8) * 1000L);
    }

    // ---------------------------------------------------------------- notify
    static void notifyDemo() throws Exception {
        Object q = new Object(); long t0 = System.nanoTime();
        Thread waiter = new Thread(() -> {
            synchronized (q) {
                try { q.wait(); } catch (InterruptedException e) { }
                System.out.printf("  第 %4.0f 毫秒：等待的线程从 wait 返回%n", (System.nanoTime() - t0) / 1e6);
            }
        }, "waiter");
        waiter.start(); sleep(100);
        System.out.println("  等待的线程进入 wait 之后，状态是 " + waiter.getState());
        synchronized (q) {
            q.notify();
            System.out.printf("  第 %4.0f 毫秒：通知的线程调用了 notify，接着在同步块里又忙了 300 毫秒%n", (System.nanoTime() - t0) / 1e6);
            sleep(150); System.out.println("  这期间等待的线程状态是 " + waiter.getState()); sleep(150);
            System.out.printf("  第 %4.0f 毫秒：通知的线程离开同步块%n", (System.nanoTime() - t0) / 1e6);
        }
        waiter.join();
        // 先通知、后等待：通知不会被记住
        Object p = new Object();
        synchronized (p) { p.notify(); }
        long t1 = System.nanoTime();
        synchronized (p) { p.wait(500); }
        System.out.printf("  没有人在等的时候 notify 一次，然后再 wait(500)：等了 %.0f 毫秒才因为超时返回%n", (System.nanoTime() - t1) / 1e6);
    }

    // ---------------------------------------------------------------- interrupt
    static void interrupt() throws Exception {
        Object lock = new Object(); CountDownLatch held = new CountDownLatch(1); long t0 = System.nanoTime();
        Thread holder = new Thread(() -> { synchronized (lock) { held.countDown(); sleep(1000); } }, "holder");
        holder.start(); held.await();
        Thread blocked = new Thread(() -> {
            synchronized (lock) {
                System.out.printf("  第 %4.0f 毫秒：等锁的线程终于进入同步块，中断标志是 %s%n", (System.nanoTime() - t0) / 1e6, Thread.currentThread().isInterrupted());
            }
        }, "blocked");
        blocked.start(); sleep(200);
        System.out.println("  等锁的线程状态：" + blocked.getState());
        blocked.interrupt(); sleep(200);
        System.out.printf("  第 %4.0f 毫秒：对它调用 interrupt 之后 200 毫秒，状态仍是 %s%n", (System.nanoTime() - t0) / 1e6, blocked.getState());
        blocked.join();
    }

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "header" -> header();
            case "cost" -> cost();
            case "contend" -> contend(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
            case "stripe" -> stripe(a[1]);
            case "dump" -> dump();
            case "notify" -> notifyDemo();
            case "interrupt" -> interrupt();
            default -> System.out.println("用法见文件头部注释");
        }
    }
}
