import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * 专题 4：同一个负载换不同的收集器跑。
 * 工作线程：不停处理一批批读数（临时对象），并替换一个常驻缓存里的条目（老年代里持续产生垃圾）。
 * 请求线程：每 1 毫秒做一件小事，记录“比计划晚了多久做完”，用来看应用感受到的延迟。
 * 工作线程另外记下每一批的耗时，最长的一批能反映它被卡住了多久。
 * 参数：-Dentries 缓存条数  -Dreplace 每批替换多少条  -Dbatch 每批多少条  -Dworkers 工作线程数
 *       -Dwarm 预热秒数（不计入结果）  -Dseconds 计入结果的秒数
 *       -Dfresh=true 每批新建一个数组来放这一批读数（默认是反复使用同一个数组）
 */
public class GcBench {
    record Reading(String meter, long ts, double kwh) {}

    static final int ENTRIES = Integer.getInteger("entries", 3_000_000);
    static final int REPLACE = Integer.getInteger("replace", 100);
    static final int BATCH = Integer.getInteger("batch", 5000);
    static final int WORKERS = Integer.getInteger("workers", 1);
    static final int WARM = Integer.getInteger("warm", 10);
    static final int SECONDS = Integer.getInteger("seconds", 20);
    static final boolean FRESH = Boolean.getBoolean("fresh");

    static volatile boolean measuring, stop;
    static final LongAdder processed = new LongAdder();
    static final long[] worstBatch = new long[64];
    static Reading[][] caches;
    static volatile double sink;

    static Reading make(long seed, long ts) {
        return new Reading("m" + (1_000_000 + (seed & 0xFFFFF)), ts, (seed >>> 20 & 0xFFFF) / 10.0);
    }

    static void worker(int id) {
        Reading[] cache = caches[id];
        long x = 88172645463325252L + id * 7919L, ts = 0;
        Reading[] batch = new Reading[BATCH];
        while (!stop) {
            long b0 = System.nanoTime();
            if (FRESH) batch = new Reading[BATCH];
            double sum = 0;
            for (int i = 0; i < BATCH; i++) {
                x ^= x << 13; x ^= x >>> 7; x ^= x << 17;
                Reading r = make(x, ts++);
                batch[i] = r;
                Reading old = cache[(int) ((x >>> 33) % cache.length)];
                sum += r.kwh() - old.kwh();
            }
            for (int i = 0; i < REPLACE; i++) {
                x ^= x << 13; x ^= x >>> 7; x ^= x << 17;
                cache[(int) ((x >>> 33) % cache.length)] = batch[i % BATCH];
            }
            sink = sum;
            if (measuring) {
                processed.add(BATCH);
                long d = System.nanoTime() - b0;
                if (d > worstBatch[id]) worstBatch[id] = d;
            }
        }
    }

    static long[] lat = new long[4_000_000];
    static int nLat;

    static void requests() {
        Reading[] cache = caches[0];
        long x = 2463534242L, next = System.nanoTime();
        while (!stop) {
            next += 1_000_000;
            long now;
            while ((now = System.nanoTime()) < next) LockSupport.parkNanos(next - now);
            StringBuilder sb = new StringBuilder(64);
            double s = 0;
            for (int i = 0; i < 20; i++) {
                x ^= x << 13; x ^= x >>> 7; x ^= x << 17;
                Reading r = cache[(int) ((x >>> 33) % cache.length)];
                s += r.kwh();
            }
            sb.append(s).append(':').append(next);
            sink = sb.toString().length();
            long late = System.nanoTime() - next;
            if (measuring && nLat < lat.length) lat[nLat++] = late;
        }
    }

    static long gcCount() { long c = 0; for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) c += b.getCollectionCount(); return c; }

    static String kb(String file, String key) throws Exception {
        for (String l : Files.readAllLines(Path.of(file))) if (l.startsWith(key)) return String.valueOf(Long.parseLong(l.replaceAll("\\D", "")) / 1024);
        return "?";
    }

    public static void main(String[] a) throws Exception {
        long t0 = System.nanoTime();
        caches = new Reading[WORKERS][ENTRIES / WORKERS];
        for (int w = 0; w < WORKERS; w++) for (int i = 0; i < caches[w].length; i++) caches[w][i] = make(i * 2654435761L + w, i);
        double fill = (System.nanoTime() - t0) / 1e9;
        long fillGcs = gcCount();
        Thread[] ts = new Thread[WORKERS];
        for (int w = 0; w < WORKERS; w++) { int id = w; ts[w] = new Thread(() -> worker(id), "worker-" + w); ts[w].start(); }
        Thread rq = new Thread(GcBench::requests, "requests"); rq.start();
        Thread.sleep(WARM * 1000L);
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        long cpu0 = os.getProcessCpuTime(), gc0 = gcCount(), w0 = System.nanoTime();
        measuring = true;
        System.out.printf("SINCE %.1f%n", ManagementFactory.getRuntimeMXBean().getUptime() / 1000.0);
        Thread.sleep(SECONDS * 1000L);
        measuring = false;
        double wall = (System.nanoTime() - w0) / 1e9, cpu = (os.getProcessCpuTime() - cpu0) / 1e9;
        long gcs = gcCount() - gc0, done = processed.sum();
        stop = true;
        for (Thread t : ts) t.join(); rq.join();
        long[] l = Arrays.copyOf(lat, nLat); Arrays.sort(l);
        StringBuilder gcNames = new StringBuilder();
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) gcNames.append(b.getName()).append('/');
        System.out.printf("装缓存 %.2f 秒，期间回收 %d 次；收集器 %s%n", fill, fillGcs, gcNames);
        long worst = 0; for (long v : worstBatch) worst = Math.max(worst, v);
        System.out.printf("RESULT 吞吐 %.0f 万条/秒  请求延迟(ms) p50 %.2f  p99 %.2f  p99.9 %.2f  最大 %.1f  最长一批 %.0f ms  GC 次数 %d  CPU %.2f 核  RSS %s MB  PSS %s MB%n",
                done / wall / 1e4, l[l.length / 2] / 1e6, l[(int) (l.length * 0.99)] / 1e6, l[(int) (l.length * 0.999)] / 1e6, l[l.length - 1] / 1e6,
                worst / 1e6, gcs, cpu / wall, kb("/proc/self/status", "VmRSS"), kb("/proc/self/smaps_rollup", "Pss:"));
    }
}
