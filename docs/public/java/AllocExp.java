// 专题 1 实验：分配为什么便宜（TLAB），以及有些对象根本不进堆（逃逸分析）
// 用法：java -cp out AllocExp tlab <线程数> | java -cp out AllocExp ea
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;

public class AllocExp {
    static final class Reading {
        final long ts; final double kwh;
        Reading(long ts, double kwh) { this.ts = ts; this.kwh = kwh; }
    }
    static long gcCount() { long c = 0; for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) c += b.getCollectionCount(); return c; }
    static long gcMillis() { long c = 0; for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) c += b.getCollectionTime(); return c; }
    static long allocated() {
        return ((com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean()).getThreadAllocatedBytes(Thread.currentThread().getId());
    }

    // 对象存进数组，方法外还能访问到：必须真的在堆里分配
    static double escaping(long n) {
        Reading[] ring = new Reading[1024];
        for (long i = 0; i < n; i++) ring[(int) (i & 1023)] = new Reading(i, i * 0.5);
        return ring[7].kwh;
    }
    // 对象只在循环体里用一下，方法外访问不到
    static double local(long n) {
        double sum = 0;
        for (long i = 0; i < n; i++) { Reading r = new Reading(i, i * 0.5); sum += r.kwh; }
        return sum;
    }

    public static void main(String[] args) throws Exception {
        long n = Long.getLong("n", 200_000_000L);
        if (args[0].equals("tlab")) {
            int threads = Integer.parseInt(args[1]);
            escaping(2_000_000);                                    // 预热，让即时编译先完成
            long g0 = gcCount(), gm0 = gcMillis(), t0 = System.nanoTime();
            Thread[] ts = new Thread[threads];
            for (int i = 0; i < threads; i++) { ts[i] = new Thread(() -> escaping(n)); ts[i].start(); }
            for (Thread t : ts) t.join();
            double sec = (System.nanoTime() - t0) / 1e9;
            System.out.printf("%d 个线程各分配 %d 个对象：%.2f 秒，每秒 %.0f 万个；GC %d 次、共 %d ms%n",
                threads, n, sec, threads * n / sec / 1e4, gcCount() - g0, gcMillis() - gm0);
        } else {
            local(2_000_000);
            long g0 = gcCount(), a0 = allocated(), t0 = System.nanoTime();
            double s = local(n);
            double sec = (System.nanoTime() - t0) / 1e9;
            System.out.printf("循环 %d 次：%.2f 秒，本线程在堆上分配了 %d MB，GC %d 次（结果 %.1f）%n",
                n, sec, (allocated() - a0) >> 20, gcCount() - g0, s);
        }
    }
}
