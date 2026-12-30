import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;

/**
 * 专题 13 的实验：线程数、队列与背压。数据全部是虚构的电表读数场景。
 * 用法：java SizingExp <模式> [参数]
 *   cpu <线程数> [线程数...]         纯计算任务（每个约 1 毫秒 CPU）
 *   io <线程数> [线程数...]          1 毫秒计算 + 9 毫秒等待
 *   down <线程数> [线程数...]        下游只有 8 个连接、每次 10 毫秒
 *   queue <队列容量|0=无界> [drop]   过载 25% 时，队列长度与"按时完成"
 *   gc <unbounded|bounded>          排队的任务对垃圾回收的影响（配合 -Xlog:gc）
 *   policy <abort|caller|discard|oldest|sem|sem-tight> [任务毫秒]   几种拒绝策略
 *   factories <cached|fixed|single> Executors 工厂方法
 *   tune                            运行时调参
 *   recv <线程数> <队列容量> [每秒到达] [等待毫秒]   接收服务压测
 *   ingest <线程数> <caller|sem|unbounded>           入库服务压测
 *   nested <父任务数> [separate]    任务在等同一个线程池里的子任务（separate：子任务换一个线程池）
 */
public class SizingExp {
    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
    static double ms(long nanos) { return nanos / 1e6; }
    static long pct(long[] sorted, double p) { return sorted.length == 0 ? 0 : sorted[(int) Math.min(sorted.length - 1, Math.floor(p * sorted.length))]; }
    static long[] sortedNonNeg(long[] a) { return Arrays.stream(a).filter(x -> x >= 0).sorted().toArray(); }

    // ---- 一段固定工作量的计算：先校准"单线程 1 毫秒能转多少圈" ----
    static long itersPerMs; static volatile long blackhole;
    static long spin(long iters) { long x = 88172645463325252L; for (long i = 0; i < iters; i++) { x ^= x << 13; x ^= x >>> 7; x ^= x << 17; } return x; }
    static void calibrate() {
        long n = 2_000_000, best = Long.MAX_VALUE;
        for (int i = 0; i < 40; i++) { long t = System.nanoTime(); blackhole += spin(n); best = Math.min(best, System.nanoTime() - t); }
        itersPerMs = (long) (n / (best / 1e6));
    }
    static void burnMs(double ms) { blackhole += spin((long) (itersPerMs * ms)); }
    static long procCpuNanos() { return ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime(); }
    static long involuntarySwitches() {
        long sum = 0;
        try (var dirs = Files.list(Path.of("/proc/self/task"))) {
            for (Path p : (Iterable<Path>) dirs::iterator)
                try { for (String l : Files.readAllLines(p.resolve("status"))) if (l.startsWith("nonvoluntary_ctxt_switches")) sum += Long.parseLong(l.replaceAll("[^0-9]", "")); } catch (Exception gone) { }
        } catch (Exception e) { return -1; }
        return sum;
    }
    static ThreadPoolExecutor fixed(int n, BlockingQueue<Runnable> q) { ThreadPoolExecutor p = new ThreadPoolExecutor(n, n, 0, TimeUnit.SECONDS, q); p.prestartAllCoreThreads(); return p; }
    static int cores() { return Runtime.getRuntime().availableProcessors(); }

    public static void main(String[] a) throws Exception {
        String mode = a.length > 0 ? a[0] : "";
        switch (mode) {
            case "cpu" -> { calibrate(); for (int i = 1; i < a.length; i++) cpu(Integer.parseInt(a[i])); }      // 同一个 JVM 里依次测，任务的计算量才一样
            case "io" -> { calibrate(); for (int i = 1; i < a.length; i++) io(Integer.parseInt(a[i])); }
            case "down" -> { calibrate(); for (int i = 1; i < a.length; i++) down(Integer.parseInt(a[i])); }
            case "queue" -> queue(Integer.parseInt(a[1]), a.length > 2 && a[2].equals("drop"));
            case "gc" -> gc(a[1]);
            case "policy" -> policy(a[1], a.length > 2 ? Integer.parseInt(a[2]) : 10);
            case "factories" -> factories(a[1]);
            case "tune" -> tune();
            case "recv" -> { calibrate(); recv(Integer.parseInt(a[1]), Integer.parseInt(a[2]), a.length > 3 ? Integer.parseInt(a[3]) : 1000, a.length > 4 ? Integer.parseInt(a[4]) : 8); }
            case "ingest" -> { calibrate(); ingest(Integer.parseInt(a[1]), a[2]); }
            case "nested" -> nested(Integer.parseInt(a[1]), a.length > 2 && a[2].equals("separate"));
            default -> System.out.println("模式：cpu | io | down | queue | gc | policy | factories | tune | recv | ingest（参数见源码开头）");
        }
        System.out.flush();
        System.exit(0);
    }

    // ---------- cpu：纯计算 ----------
    static void cpu(int threads) throws Exception {
        int tasks = 6000;                                               // 每个约 1 毫秒，共约 6 秒的计算量
        ThreadPoolExecutor pool = fixed(threads, new LinkedBlockingQueue<>());
        long[] dur = new long[tasks]; CountDownLatch done = new CountDownLatch(tasks);
        long cs0 = involuntarySwitches(), cpu0 = procCpuNanos(), t0 = System.nanoTime();
        for (int i = 0; i < tasks; i++) { int id = i; pool.execute(() -> { long s = System.nanoTime(); burnMs(1); dur[id] = System.nanoTime() - s; done.countDown(); }); }
        done.await();
        long el = System.nanoTime() - t0, cpu = procCpuNanos() - cpu0, cs = involuntarySwitches() - cs0;
        long[] d = sortedNonNeg(dur);
        System.out.printf("  纯计算，%3d 个线程：每秒完成 %5.0f 个；单个任务从开始到结束：中位数 %.1f 毫秒，99%% 分位 %.1f 毫秒，最长 %.0f 毫秒；被动切换 %d 次；CPU 用了 %.0f%%（%d 核满载为 100%%）%n",
                threads, tasks / (el / 1e9), ms(pct(d, 0.5)), ms(pct(d, 0.99)), ms(d[d.length - 1]), cs, 100.0 * cpu / el / cores(), cores());
        pool.shutdownNow(); pool.awaitTermination(5, TimeUnit.SECONDS);
    }

    // ---------- io：1 毫秒计算 + 9 毫秒等待 ----------
    static void io(int threads) throws Exception {
        int seconds = 4, tasks = 14_000;
        ThreadPoolExecutor pool = fixed(threads, new LinkedBlockingQueue<>());
        long[] dur = new long[tasks]; Arrays.fill(dur, -1); AtomicInteger finished = new AtomicInteger();
        long cpu0 = procCpuNanos(), t0 = System.nanoTime();
        for (int i = 0; i < tasks; i++) { int id = i; pool.execute(() -> { long s = System.nanoTime(); burnMs(1); sleep(9); dur[id] = System.nanoTime() - s; finished.incrementAndGet(); }); }
        sleep(seconds * 1000L);
        int n = finished.get(); long el = System.nanoTime() - t0, cpu = procCpuNanos() - cpu0;
        pool.shutdownNow(); pool.awaitTermination(5, TimeUnit.SECONDS);
        long[] d = sortedNonNeg(dur);
        System.out.printf("  1 毫秒计算 + 9 毫秒等待，%3d 个线程：每秒完成 %5.0f 个；单个任务耗时中位数 %.1f 毫秒，99%% 分位 %.1f 毫秒；CPU 用了 %.0f%%%n",
                threads, n / (el / 1e9), ms(pct(d, 0.5)), ms(pct(d, 0.99)), 100.0 * cpu / el / cores());
    }

    // ---------- down：下游只有 8 个连接 ----------
    static void down(int threads) throws Exception {
        int seconds = 4, tasks = 8000;
        Semaphore db = new Semaphore(8, true);                          // 假想的数据库连接池：8 个连接
        ThreadPoolExecutor pool = fixed(threads, new LinkedBlockingQueue<>());
        long[] waitConn = new long[tasks], dur = new long[tasks]; Arrays.fill(waitConn, -1); Arrays.fill(dur, -1);
        AtomicInteger finished = new AtomicInteger();
        long t0 = System.nanoTime();
        for (int i = 0; i < tasks; i++) { int id = i; pool.execute(() -> {
            long s = System.nanoTime(); burnMs(0.2);
            long w = System.nanoTime();
            try { db.acquire(); } catch (InterruptedException e) { return; }
            try { waitConn[id] = System.nanoTime() - w; sleep(10); } finally { db.release(); }
            dur[id] = System.nanoTime() - s; finished.incrementAndGet(); }); }
        sleep(seconds * 1000L);
        int n = finished.get(); long el = System.nanoTime() - t0;
        pool.shutdownNow(); pool.awaitTermination(5, TimeUnit.SECONDS);
        long[] w = sortedNonNeg(waitConn), d = sortedNonNeg(dur);
        System.out.printf("  下游 8 个连接、每次 10 毫秒，%3d 个线程：每秒完成 %4.0f 个；任务里等连接的时间中位数 %.1f 毫秒；单个任务耗时中位数 %.1f 毫秒%n",
                threads, n / (el / 1e9), ms(pct(w, 0.5)), ms(pct(d, 0.5)));
    }

    // ---------- queue：过载时，队列长度与按时完成 ----------
    static void queue(int cap, boolean dropStale) throws Exception {
        int rate = 1000, seconds = 8, total = rate * seconds; long deadline = 300_000_000L;
        BlockingQueue<Runnable> q = cap > 0 ? new ArrayBlockingQueue<>(cap) : new LinkedBlockingQueue<>();
        ThreadPoolExecutor pool = fixed(8, q);                          // 8 个线程 × 每个任务 10 毫秒 = 每秒 800 个
        long[] waitNs = new long[total], doneNs = new long[total]; Arrays.fill(waitNs, -1); Arrays.fill(doneNs, -1);
        AtomicInteger rejected = new AtomicInteger(), finished = new AtomicInteger(), skipped = new AtomicInteger(), maxQ = new AtomicInteger();
        AtomicBoolean stop = new AtomicBoolean();
        Thread sampler = new Thread(() -> { while (!stop.get()) { maxQ.accumulateAndGet(q.size(), Math::max); sleep(20); } }); sampler.setDaemon(true); sampler.start();
        long start = System.nanoTime(), due = start, gap = 1_000_000_000L / rate;
        for (int i = 0; i < total; i++) {
            long wait = due - System.nanoTime(); if (wait > 0) LockSupport.parkNanos(wait);
            int id = i; long submitted = System.nanoTime();
            try { pool.execute(() -> {
                long w = System.nanoTime() - submitted; waitNs[id] = w;
                if (dropStale && w > deadline - 50_000_000L) { skipped.incrementAndGet(); finished.incrementAndGet(); return; }   // 已经等了 250 毫秒以上，做完也超时，不做
                sleep(10); doneNs[id] = System.nanoTime() - submitted; finished.incrementAndGet(); }); }
            catch (RejectedExecutionException e) { rejected.incrementAndGet(); }
            due += gap;
        }
        long arrivalsEnd = System.nanoTime();
        while (finished.get() + rejected.get() < total) sleep(10);
        double drain = (System.nanoTime() - arrivalsEnd) / 1e9; stop.set(true);
        long[] w = sortedNonNeg(waitNs); int onTime = 0, late = 0;
        for (long d : doneNs) if (d >= 0) { if (d <= deadline) onTime++; else late++; }
        System.out.printf("  队列 %-12s 到达 %d：拒绝 %4d，按时完成 %4d（%2.0f%%），超过 300 毫秒才完成 %4d，%s队列最长 %4d；等待时间中位数 %4.0f 毫秒、99%% 分位 %4.0f 毫秒；到达停止后 %.1f 秒做完%n",
                (cap > 0 ? "容量 " + cap : "无界") + (dropStale ? "+丢弃" : ""), total, rejected.get(), onTime, 100.0 * onTime / total, late,
                dropStale ? "出队时已等了 250 毫秒以上而丢弃 " + skipped.get() + "，" : "", maxQ.get(), ms(pct(w, 0.5)), ms(pct(w, 0.99)), drain);
        pool.shutdownNow();
    }

    // ---------- gc：排队的任务与垃圾回收 ----------
    static void gc(String kind) throws Exception {
        boolean bounded = kind.equals("bounded");
        BlockingQueue<Runnable> q = bounded ? new ArrayBlockingQueue<>(200) : new LinkedBlockingQueue<>();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, q, new ThreadPoolExecutor.CallerRunsPolicy());
        int rate = 10_000, seconds = 15, total = rate * seconds;
        AtomicInteger finished = new AtomicInteger(); AtomicLong maxOld = new AtomicLong(); AtomicInteger maxQ = new AtomicInteger();
        MemoryPoolMXBean old = ManagementFactory.getMemoryPoolMXBeans().stream().filter(p -> p.getName().contains("Old")).findFirst().orElseThrow();
        AtomicBoolean stop = new AtomicBoolean();
        Thread sampler = new Thread(() -> { while (!stop.get()) { maxOld.accumulateAndGet(old.getUsage().getUsed(), Math::max); maxQ.accumulateAndGet(q.size(), Math::max); sleep(100); } });
        sampler.setDaemon(true); sampler.start();
        long start = System.nanoTime(), due = start, gap = 1_000_000_000L / rate; int submitted = 0;
        while (submitted < total && System.nanoTime() - start < seconds * 1_000_000_000L) {
            long wait = due - System.nanoTime(); if (wait > 0) LockSupport.parkNanos(wait);
            byte[] batch = new byte[2048];                               // 一批读数，约 2 KB
            pool.execute(() -> { batch[0]++; sleep(1); finished.incrementAndGet(); });
            submitted++; due += gap;
        }
        double el = (System.nanoTime() - start) / 1e9; int doneAtStop = finished.get();
        stop.set(true);
        long gcCount = 0, gcMs = 0;
        for (var g : ManagementFactory.getGarbageCollectorMXBeans()) { gcCount += g.getCollectionCount(); gcMs += g.getCollectionTime(); }
        System.out.printf("  %s：%.0f 秒里提交了 %d 个任务（每秒 %.0f 个），做完 %d 个，队列最长 %d；老年代最多用到 %d MB；垃圾回收 %d 次，共 %d 毫秒%n",
                bounded ? "有界队列(200) + 满了由提交者自己执行" : "无界队列", el, submitted, submitted / el, doneAtStop, maxQ.get(), maxOld.get() >> 20, gcCount, gcMs);
        pool.shutdownNow();
    }

    // ---------- policy：拒绝策略 ----------
    static void policy(String kind, int taskMs) throws Exception {
        int rate = 1600, seconds = 5, total = rate * seconds, threads = 8, cap = 80;
        AtomicInteger byPool = new AtomicInteger(), byCaller = new AtomicInteger(), exceptions = new AtomicInteger();
        RejectedExecutionHandler h = switch (kind) {
            case "abort", "sem", "sem-tight" -> new ThreadPoolExecutor.AbortPolicy();
            case "caller" -> new ThreadPoolExecutor.CallerRunsPolicy();
            case "discard" -> new ThreadPoolExecutor.DiscardPolicy();
            case "oldest" -> new ThreadPoolExecutor.DiscardOldestPolicy();
            default -> throw new IllegalArgumentException(kind);
        };
        // sem：先拿到名额才提交，名额 = 线程数 + 80。在途的任务数由信号量封顶，队列本身用无界的
        // （如果队列也设成容量 80，任务在归还名额时线程还没回去取下一个，队列是满的，新提交会被拒绝）
        boolean sem = kind.startsWith("sem");
        BlockingQueue<Runnable> queue = kind.equals("sem") ? new LinkedBlockingQueue<>() : new ArrayBlockingQueue<>(cap);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, queue, h);
        pool.prestartAllCoreThreads();
        Semaphore slots = new Semaphore(threads + cap);
        Thread caller = Thread.currentThread();
        long[] waitNs = new long[total]; Arrays.fill(waitNs, -1);
        long start = System.nanoTime(), due = start, gap = 1_000_000_000L / rate, end = start + seconds * 1_000_000_000L;
        long maxStall = 0, maxBehind = 0, inSubmit = 0; int attempts = 0;
        for (int i = 0; i < total && System.nanoTime() < end; i++) {
            long wait = due - System.nanoTime(); if (wait > 0) LockSupport.parkNanos(wait);
            int id = i; long t = System.nanoTime(); maxBehind = Math.max(maxBehind, t - due);
            Runnable task = () -> {
                waitNs[id] = System.nanoTime() - t;
                if (Thread.currentThread() == caller) byCaller.incrementAndGet(); else byPool.incrementAndGet();
                sleep(taskMs);
            };
            try {
                if (sem) { slots.acquire(); pool.execute(() -> { try { task.run(); } finally { slots.release(); } }); }
                else pool.execute(task);
            } catch (RejectedExecutionException e) { exceptions.incrementAndGet(); if (sem) slots.release(); }
            long spent = System.nanoTime() - t;
            attempts++; inSubmit += spent; maxStall = Math.max(maxStall, spent); due += gap;
        }
        double el = (System.nanoTime() - start) / 1e9;
        pool.shutdown(); pool.awaitTermination(30, TimeUnit.SECONDS);
        int executed = byPool.get() + byCaller.get(); long[] w = sortedNonNeg(waitNs);
        String name = switch (kind) { case "abort" -> "AbortPolicy（默认）"; case "caller" -> "CallerRunsPolicy"; case "discard" -> "DiscardPolicy"; case "oldest" -> "DiscardOldestPolicy";
            case "sem" -> "先拿信号量再提交（队列无界）"; default -> "先拿信号量再提交（队列容量也是 80）"; };
        System.out.printf("  %s，每个任务 %d 毫秒：%d 秒里提交者发起了 %d 次提交（计划 %d 次）%n"
                        + "    线程池执行 %d，提交者自己执行 %d，收到拒绝异常 %d，悄悄丢掉 %d；提交者有 %.0f%% 的时间花在提交调用里，单次最长 %.0f 毫秒，最后落后计划 %.1f 秒；被执行的任务等待 99%% 分位 %.0f 毫秒%n",
                name, taskMs, seconds, attempts, total, byPool.get(), byCaller.get(), exceptions.get(), attempts - executed - exceptions.get(),
                100.0 * inSubmit / (el * 1e9), ms(maxStall), ms(maxBehind) / 1000, ms(pct(w, 0.99)));
    }

    // ---------- factories：Executors 工厂方法 ----------
    static long rssMb() throws Exception { for (String l : Files.readAllLines(Path.of("/proc/self/status"))) if (l.startsWith("VmRSS:")) return Long.parseLong(l.replaceAll("[^0-9]", "")) / 1024; return -1; }
    static void factories(String kind) throws Exception {
        switch (kind) {
            case "cached" -> {
                ThreadPoolExecutor pool = (ThreadPoolExecutor) Executors.newCachedThreadPool();
                long rss0 = rssMb(), t0 = System.nanoTime(); int n = 3000;
                CountDownLatch started = new CountDownLatch(n);
                for (int i = 0; i < n; i++) pool.execute(() -> { started.countDown(); sleep(3000); });   // 下游卡住 3 秒
                started.await();
                System.out.printf("  newCachedThreadPool()：%d 个各卡 3 秒的任务同时到：%.2f 秒内建了 %d 个线程；进程常驻内存 %d MB → %d MB%n",
                        n, (System.nanoTime() - t0) / 1e9, pool.getPoolSize(), rss0, rssMb());
                System.out.println("    它的参数：核心 " + pool.getCorePoolSize() + "，最大 " + pool.getMaximumPoolSize() + "，空闲 " + pool.getKeepAliveTime(TimeUnit.SECONDS) + " 秒回收，队列 " + pool.getQueue().getClass().getSimpleName());
                pool.shutdownNow();
            }
            case "fixed" -> {
                ThreadPoolExecutor pool = (ThreadPoolExecutor) Executors.newFixedThreadPool(2);
                System.out.println("  newFixedThreadPool(2)：核心 " + pool.getCorePoolSize() + "，最大 " + pool.getMaximumPoolSize() + "，队列 " + pool.getQueue().getClass().getSimpleName()
                        + "，剩余容量 " + pool.getQueue().remainingCapacity() + "。任务处理得慢（每个 100 毫秒）、每个带 10 KB 数据，提交不设限：");
                Runtime rt = Runtime.getRuntime(); long t0 = System.nanoTime(); int lastQ = 0; long next = t0;
                try {
                    for (;;) {
                        byte[] payload = new byte[10_240];
                        pool.execute(() -> { payload[0]++; sleep(100); });
                        if (System.nanoTime() >= next) {
                            lastQ = pool.getQueue().size();
                            System.out.printf("    第 %.1f 秒：队列里 %d 个任务，堆已用 %d MB（上限 %d MB）%n", (System.nanoTime() - t0) / 1e9, lastQ, (rt.totalMemory() - rt.freeMemory()) >> 20, rt.maxMemory() >> 20);
                            next += 500_000_000L;
                        }
                    }
                } catch (OutOfMemoryError e) {
                    int q = pool.getQueue().size(); pool.getQueue().clear();
                    System.out.printf("    第 %.1f 秒：提交任务的线程收到 %s，这时队列里有 %d 个任务%n", (System.nanoTime() - t0) / 1e9, e, q);
                }
                pool.shutdownNow();
            }
            default -> {
                ExecutorService single = Executors.newSingleThreadExecutor();
                System.out.println("  newSingleThreadExecutor() 返回的类：" + single.getClass().getName() + "；是不是 ThreadPoolExecutor：" + (single instanceof ThreadPoolExecutor) + "（拿不到队列长度，也改不了参数）");
                single.shutdownNow();
                ScheduledThreadPoolExecutor s = (ScheduledThreadPoolExecutor) Executors.newScheduledThreadPool(2);
                System.out.println("  newScheduledThreadPool(2)：核心 " + s.getCorePoolSize() + "，最大 " + s.getMaximumPoolSize() + "，队列 " + s.getQueue().getClass().getSimpleName() + "（无界）");
                s.shutdownNow();
            }
        }
    }

    // ---------- nested：任务在等同一个线程池里的子任务 ----------
    static void nested(int parents, boolean separate) throws Exception {
        AtomicInteger seq = new AtomicInteger(), seq2 = new AtomicInteger();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                r -> { Thread t = new Thread(r, "ingest-worker-" + seq.incrementAndGet()); t.setDaemon(true); return t; });
        ThreadPoolExecutor childPool = !separate ? pool : new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                r -> { Thread t = new Thread(r, "delta-worker-" + seq2.incrementAndGet()); t.setDaemon(true); return t; });
        List<Future<String>> fs = new ArrayList<>();
        long t0 = System.nanoTime();
        for (int i = 1; i <= parents; i++) {
            int id = i;
            fs.add(pool.submit(() -> {                                   // 父任务：处理一批读数
                sleep(50);                                               // 先做一点自己的事（解析这一批）
                Future<String> child = childPool.submit(() -> { sleep(20); return "批 " + id + " 的增量"; });   // 子任务：按电表算增量
                return child.get();                                      // 等子任务的结果
            }));
        }
        long deadline = System.nanoTime() + 2_000_000_000L; int done = 0;
        while (System.nanoTime() < deadline) { done = 0; for (Future<String> f : fs) if (f.isDone()) done++; if (done == parents) break; sleep(10); }
        double took = ms(System.nanoTime() - t0);
        System.out.printf("  4 个线程的线程池，%d 个父任务同时到，每个父任务把子任务交给%s并等结果：%s%n", parents,
                separate ? "另一个线程池" : "同一个线程池",
                done == parents ? String.format("全部做完，用了 %.0f 毫秒", took) : "2 秒后做完 " + done + " 个，再等也不会有变化");
        if (done < parents) {
            System.out.println("    线程池：" + pool.toString().replaceAll(".*\\[", "["));
            Map<String, Integer> where = new TreeMap<>();
            for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                if (!e.getKey().getName().startsWith("ingest-worker-")) continue;
                String top = "?";
                for (StackTraceElement f : e.getValue()) if (f.getClassName().equals("java.util.concurrent.FutureTask") && f.getMethodName().equals("get")) top = "FutureTask.get()";
                where.merge(e.getKey().getState() + "，停在 " + top, 1, Integer::sum);
            }
            System.out.println("    4 个工作线程：" + where);
            long[] dead = ManagementFactory.getThreadMXBean().findDeadlockedThreads();
            System.out.println("    ThreadMXBean.findDeadlockedThreads() = " + (dead == null ? "null（JVM 不认为这是死锁）" : Arrays.toString(dead)));
            if (Long.getLong("hold", 0) > 0) {
                System.out.println("READY pid=" + ProcessHandle.current().pid()); System.out.flush();
                sleep(Long.getLong("hold") * 1000);
            }
        }
        System.exit(0);
    }

    // ---------- tune：运行时调参 ----------
    static String st(ThreadPoolExecutor p) { return "线程数 " + p.getPoolSize() + "、在忙 " + p.getActiveCount() + "、队列里 " + p.getQueue().size(); }
    static void tune() throws Exception {
        ThreadPoolExecutor p = new ThreadPoolExecutor(2, 4, 1, TimeUnit.SECONDS, new ArrayBlockingQueue<>(100));
        for (int i = 0; i < 60; i++) p.execute(() -> sleep(300));
        sleep(50);
        System.out.println("  核心 2、最大 4、队列容量 100、空闲 1 秒回收；提交 60 个各 300 毫秒的任务：" + st(p));
        try { p.setCorePoolSize(8); System.out.println("  setCorePoolSize(8)：成功，" + st(p)); }
        catch (IllegalArgumentException e) { System.out.println("  直接 setCorePoolSize(8)：" + e.getClass().getSimpleName() + "（核心数不能大于最大线程数 " + p.getMaximumPoolSize() + "），参数没有变"); }
        p.setMaximumPoolSize(8); p.setCorePoolSize(8); sleep(50);
        System.out.println("  先 setMaximumPoolSize(8) 再 setCorePoolSize(8)：" + st(p) + "（队列里有任务，新线程立刻建出来）");
        while (p.getCompletedTaskCount() < 60) sleep(50);
        sleep(100);
        System.out.println("  任务全部做完：" + st(p));
        long t0 = System.nanoTime();
        p.setCorePoolSize(2);
        sleep(200); String early = st(p);
        while (p.getPoolSize() > 2) sleep(20);
        System.out.printf("  setCorePoolSize(2)：0.2 秒后 %s；过了 %.1f 秒线程数才降到 2（要等空闲满 1 秒）%n", early, (System.nanoTime() - t0) / 1e9);
        try { p.setMaximumPoolSize(1); } catch (IllegalArgumentException e) { System.out.println("  setMaximumPoolSize(1)（小于核心数 2）：" + e.getClass().getSimpleName()); }
        p.setMaximumPoolSize(2);
        System.out.println("  队列：" + p.getQueue().getClass().getSimpleName() + "，剩余容量 " + p.getQueue().remainingCapacity() + "；ThreadPoolExecutor 没有更换队列的方法，"
                + "ArrayBlockingQueue 的数组字段 items 是 final：" + Modifier.isFinal(ArrayBlockingQueue.class.getDeclaredField("items").getModifiers())
                + "，LinkedBlockingQueue 的 capacity 是 final：" + Modifier.isFinal(LinkedBlockingQueue.class.getDeclaredField("capacity").getModifiers()));
        p.shutdownNow();

        ThreadPoolExecutor idle = new ThreadPoolExecutor(2, 8, 1, TimeUnit.SECONDS, new ArrayBlockingQueue<>(100));
        idle.prestartAllCoreThreads();
        idle.setCorePoolSize(6); sleep(100);
        System.out.println("  另一个空闲的线程池（核心 2，队列是空的）setCorePoolSize(6)：" + st(idle) + "（没有排队的任务，不会预先建线程）");
        idle.allowCoreThreadTimeOut(true); sleep(1300);
        System.out.println("  allowCoreThreadTimeOut(true) 并空闲 1.3 秒：" + st(idle));
        idle.shutdownNow();
    }

    // ---------- recv：接收服务（开环压测） ----------
    static void recv(int threads, int cap, int rate, int waitMs) throws Exception {
        int seconds = 6, total = rate * seconds; long deadline = 200_000_000L;
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(cap));
        pool.prestartAllCoreThreads();
        long[] waitNs = new long[total], doneNs = new long[total]; Arrays.fill(waitNs, -1); Arrays.fill(doneNs, -1);
        AtomicInteger rejected = new AtomicInteger(), finished = new AtomicInteger(); LongAdder activeSum = new LongAdder(), samples = new LongAdder();
        AtomicBoolean stop = new AtomicBoolean();
        Thread sampler = new Thread(() -> { while (!stop.get()) { activeSum.add(pool.getActiveCount()); samples.increment(); sleep(20); } }); sampler.setDaemon(true); sampler.start();
        long cpu0 = procCpuNanos(), start = System.nanoTime(), due = start, gap = 1_000_000_000L / rate, maxBehind = 0;
        for (int i = 0; i < total; i++) {
            long wait = due - System.nanoTime(); if (wait > 0) LockSupport.parkNanos(wait);
            int id = i; long t = System.nanoTime(); maxBehind = Math.max(maxBehind, t - due);
            try { pool.execute(() -> { waitNs[id] = System.nanoTime() - t; burnMs(1); sleep(waitMs); doneNs[id] = System.nanoTime() - t; finished.incrementAndGet(); }); }   // 校验 1 毫秒 + 等 Kafka 确认
            catch (RejectedExecutionException e) { rejected.incrementAndGet(); }
            due += gap;
        }
        long el = System.nanoTime() - start, cpu = procCpuNanos() - cpu0; stop.set(true);
        while (finished.get() + rejected.get() < total) sleep(10);
        long[] w = sortedNonNeg(waitNs), d = sortedNonNeg(doneNs); int onTime = 0; for (long x : d) if (x <= deadline) onTime++;
        System.out.printf("  接收服务：每秒到达 %d、等待 %d 毫秒；线程 %2d、队列 %3d：拒绝 %4.1f%%，200 毫秒内完成 %5.1f%%；延迟中位数 %5.1f 毫秒、99%% 分位 %5.1f 毫秒（其中排队 99%% 分位 %5.1f）；平均在忙线程 %4.1f；CPU %2.0f%%；压测线程最多落后 %.0f 毫秒%n",
                rate, waitMs, threads, cap, 100.0 * rejected.get() / total, 100.0 * onTime / total, ms(pct(d, 0.5)), ms(pct(d, 0.99)), ms(pct(w, 0.99)),
                activeSum.sum() / (double) samples.sum(), 100.0 * cpu / el / cores(), ms(maxBehind));
        pool.shutdownNow();
    }

    // ---------- ingest：入库服务（拉取循环 → 线程池 → 数据库） ----------
    static void ingest(int threads, String kind) throws Exception {
        int seconds = 6;
        Semaphore db = new Semaphore(8, true);                          // 数据库连接池：8 个连接，每批写入 30 毫秒
        BlockingQueue<Runnable> q = kind.equals("caller") ? new ArrayBlockingQueue<>(threads * 2) : new LinkedBlockingQueue<>();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, q,
                kind.equals("caller") ? new ThreadPoolExecutor.CallerRunsPolicy() : new ThreadPoolExecutor.AbortPolicy());
        pool.prestartAllCoreThreads();
        Semaphore slots = new Semaphore(threads * 3);                   // sem：在途最多"线程数 × 3"批，由信号量封顶，队列用无界的
        AtomicInteger finished = new AtomicInteger(), maxQ = new AtomicInteger(); LongAdder connWait = new LongAdder();
        Thread caller = Thread.currentThread(); AtomicInteger byCaller = new AtomicInteger();
        Runnable batch = () -> {
            if (Thread.currentThread() == caller) byCaller.incrementAndGet();
            burnMs(0.5);                                                 // 解析、按电表算增量
            long w = System.nanoTime();
            try { db.acquire(); } catch (InterruptedException e) { return; }
            try { connWait.add(System.nanoTime() - w); sleep(30); } finally { db.release(); }
            finished.incrementAndGet();
        };
        long start = System.nanoTime(), end = start + seconds * 1_000_000_000L, lastPoll = start, maxPollGap = 0; long polled = 0;
        while (System.nanoTime() < end) {
            long now = System.nanoTime(); maxPollGap = Math.max(maxPollGap, now - lastPoll); lastPoll = now;
            sleep(1);                                                    // 一次拉取：积压很多，每次都拿回 20 批
            for (int i = 0; i < 20; i++) {
                if (kind.equals("sem")) { slots.acquire(); pool.execute(() -> { try { batch.run(); } finally { slots.release(); } }); }
                else pool.execute(batch);
                polled++;
            }
            maxQ.accumulateAndGet(q.size(), Math::max);
        }
        double el = (System.nanoTime() - start) / 1e9; int done = finished.get();
        Runtime rt = Runtime.getRuntime();
        String name = switch (kind) { case "caller" -> "有界队列 + CallerRunsPolicy"; case "sem" -> "信号量限制在途批数"; default -> "无界队列（不设背压）"; };
        System.out.printf("  入库服务，%2d 个线程，%s：%d 秒拉回 %d 批，写完 %d 批（每秒 %.0f 批）；进程里积压 %d 批；两次拉取的最长间隔 %.0f 毫秒；每批等连接平均 %.0f 毫秒%s%n",
                threads, name, seconds, polled, done, done / el, q.size(), ms(maxPollGap), done == 0 ? 0 : ms(connWait.sum() / Math.max(1, done)),
                kind.equals("caller") ? "；拉取线程自己写了 " + byCaller.get() + " 批" : "");
        pool.shutdownNow();
    }
}
