import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;

/**
 * 专题 12 的实验：线程池的工作原理。数据全部是虚构的电表读数场景。
 * 用法：java PoolExp <模式> [参数]
 *   cost                 新建线程与复用线程的成本
 *   steps                最小例子：核心 2、最大 4、队列容量 3，依次提交 9 个任务
 *   lazy                 线程是按需创建的
 *   shapes               几种"参数组合"的实际效果（核心为 0、无界队列等）
 *   burst <linked|array|linked100|sync>   同一波洪峰下几种队列的表现
 *   shrink               空闲线程的回收：留下来的是哪几个
 *   exception            任务抛异常之后：execute 与 submit
 *   sched                定时线程池：固定频率、固定间隔、异常、慢任务
 *   reject               拒绝时的异常信息
 *   dump                 给线程转储用：几个线程池各自停在哪
 */
public class PoolExp {
    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { throw new RuntimeException(e); } }
    static double ms(long nanos) { return nanos / 1e6; }
    static long pct(long[] sorted, double p) { return sorted.length == 0 ? 0 : sorted[(int) Math.min(sorted.length - 1, Math.floor(p * sorted.length))]; }

    public static void main(String[] a) throws Exception {
        String mode = a.length > 0 ? a[0] : "";
        switch (mode) {
            case "cost" -> cost();
            case "steps" -> steps();
            case "lazy" -> lazy();
            case "shapes" -> shapes();
            case "burst" -> burst(a[1]);
            case "shrink" -> shrink();
            case "exception" -> exception();
            case "sched" -> sched();
            case "reject" -> reject();
            case "dump" -> dump();
            default -> System.out.println("模式：cost | steps | lazy | shapes | burst <linked|array|linked100|sync> | shrink | exception | sched | reject | dump");
        }
        System.out.flush();
        System.exit(0);
    }

    // ---------- cost：新建线程与复用线程 ----------
    static long statusKb(String key) throws Exception {
        for (String l : Files.readAllLines(Path.of("/proc/self/status")))
            if (l.startsWith(key + ":")) return Long.parseLong(l.replaceAll("[^0-9]", ""));
        return -1;
    }
    static volatile long sink;
    static void cost() throws Exception {
        int n = 20_000;
        Runnable tiny = () -> sink++;                                   // 任务本身几乎不花时间
        for (int round = 0; round < 3; round++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < n; i++) { Thread t = new Thread(tiny); t.start(); t.join(); }
            long perNew = (System.nanoTime() - t0) / n;

            ExecutorService one = Executors.newFixedThreadPool(1);
            one.submit(tiny).get();
            t0 = System.nanoTime();
            for (int i = 0; i < n; i++) one.submit(tiny).get();          // 交给池里的线程，并等它做完
            long perHandoff = (System.nanoTime() - t0) / n;

            int big = 2_000_000;
            CountDownLatch done = new CountDownLatch(big);
            Runnable counted = () -> { sink++; done.countDown(); };
            t0 = System.nanoTime();
            for (int i = 0; i < big; i++) one.execute(counted);          // 一口气交出去，线程一直有活干
            done.await();
            long perBatch = (System.nanoTime() - t0) / big;
            one.shutdown();
            if (round > 0) System.out.printf("  每个任务：新建一个线程来做 %.1f 微秒；交给池里的线程并等它做完 %.1f 微秒；连续交给池里的线程 %.2f 微秒%n",
                    perNew / 1e3, perHandoff / 1e3, perBatch / 1e3);
        }
        // 内存：2000 个什么都不做、只是挂起的线程
        System.gc(); sleep(200);
        long rss0 = statusKb("VmRSS"), vsz0 = statusKb("VmSize");
        int threads = 2000;
        CountDownLatch started = new CountDownLatch(threads), release = new CountDownLatch(1);
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> { started.countDown(); try { release.await(); } catch (InterruptedException e) { } }, "idle-" + i);
            t.setDaemon(true); t.start();
        }
        started.await(); sleep(300);
        long rss1 = statusKb("VmRSS"), vsz1 = statusKb("VmSize");
        System.out.printf("  %d 个挂起的线程：进程的虚拟内存多了 %d MB（每个 %d KB），实际占用的物理内存多了 %d MB（每个 %d KB）%n",
                threads, (vsz1 - vsz0) / 1024, (vsz1 - vsz0) / threads, (rss1 - rss0) / 1024, (rss1 - rss0) / threads);
        if (Long.getLong("hold", 0) > 0) {                               // 留给脚本用 jcmd 看 NMT 的 Thread 一项
            System.out.println("READY pid=" + ProcessHandle.current().pid()); System.out.flush();
            sleep(Long.getLong("hold") * 1000);
        }
        release.countDown();
    }

    // ---------- steps：最小例子 ----------
    static void steps() throws Exception {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 4, 1, TimeUnit.SECONDS, new ArrayBlockingQueue<>(3));
        System.out.println("  线程池：核心 2，最大 4，队列容量 3（ArrayBlockingQueue），空闲 1 秒回收。任务开始后都先卡住不结束");
        CountDownLatch gate = new CountDownLatch(1);
        List<String> startOrder = Collections.synchronizedList(new ArrayList<>());
        for (int k = 1; k <= 9; k++) {
            int id = k; int sizeBefore = pool.getPoolSize(), queueBefore = pool.getQueue().size();
            String what;
            try {
                pool.execute(() -> {
                    startOrder.add("任务" + id + "(" + Thread.currentThread().getName().replace("pool-1-", "") + ")");
                    try { gate.await(); } catch (InterruptedException e) { }
                    sleep(30L * id);                                     // 放行后各任务错开结束，线程按先后回去取队列里的任务
                });
                sleep(30);
                what = pool.getPoolSize() > sizeBefore ? "新建一个线程，直接执行它" : pool.getQueue().size() > queueBefore ? "放进队列" : "交给了空闲线程";
            } catch (RejectedExecutionException e) { what = "被拒绝（RejectedExecutionException）"; }
            System.out.printf("  提交任务 %d：%-32s 之后线程数 %d，队列里 %d 个%n", id, what, pool.getPoolSize(), pool.getQueue().size());
        }
        gate.countDown();
        pool.shutdown(); pool.awaitTermination(10, TimeUnit.SECONDS);
        System.out.println("  各任务开始执行的先后：" + String.join(" → ", startOrder));
    }

    // ---------- lazy：按需创建 ----------
    static void lazy() throws Exception {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        System.out.println("  刚创建（核心 4）：线程数 " + pool.getPoolSize());
        for (int k = 1; k <= 6; k++) {
            String[] who = new String[1];
            pool.submit(() -> who[0] = Thread.currentThread().getName()).get();
            sleep(20);                                                   // 这时前面的线程都已经空闲
            System.out.printf("  第 %d 个任务（前面的任务都已做完）：由 %s 执行，之后线程数 %d%n", k, who[0], pool.getPoolSize());
        }
        pool.shutdown();
        ThreadPoolExecutor warm = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        int started = warm.prestartAllCoreThreads();
        System.out.printf("  prestartAllCoreThreads() 启动了 %d 个线程，线程数 %d%n", started, warm.getPoolSize());
        warm.shutdown();
    }

    // ---------- shapes：几种参数组合 ----------
    static void shape(String name, ThreadPoolExecutor pool, int tasks) throws Exception {
        long t0 = System.nanoTime(); int rejected = 0;
        CountDownLatch done = new CountDownLatch(tasks);
        for (int i = 0; i < tasks; i++) {
            try { pool.execute(() -> { sleep(200); done.countDown(); }); }
            catch (RejectedExecutionException e) { rejected++; done.countDown(); }
        }
        done.await();
        System.out.printf("  %-58s %2d 个各 200 毫秒的任务：最多用到 %2d 个线程，拒绝 %2d 个，全部做完用了 %.1f 秒%n",
                name, tasks, pool.getLargestPoolSize(), rejected, (System.nanoTime() - t0) / 1e9);
        pool.shutdownNow();
    }
    static void shapes() throws Exception {
        shape("核心 4、最大 64、无界队列 LinkedBlockingQueue()", new ThreadPoolExecutor(4, 64, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>()), 64);
        shape("核心 4、最大 64、有界队列 ArrayBlockingQueue(10)", new ThreadPoolExecutor(4, 64, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(10)), 64);
        shape("核心 4、最大 64、直接交接 SynchronousQueue", new ThreadPoolExecutor(4, 64, 60, TimeUnit.SECONDS, new SynchronousQueue<>()), 64);
        shape("核心 4、最大 16、直接交接 SynchronousQueue", new ThreadPoolExecutor(4, 16, 60, TimeUnit.SECONDS, new SynchronousQueue<>()), 64);
        shape("核心 0、最大 8、无界队列 LinkedBlockingQueue()", new ThreadPoolExecutor(0, 8, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>()), 8);
        shape("核心 0、最大 8、直接交接 SynchronousQueue", new ThreadPoolExecutor(0, 8, 60, TimeUnit.SECONDS, new SynchronousQueue<>()), 8);
    }

    // ---------- burst：同一波洪峰，三种队列 ----------
    static void burst(String kind) throws Exception {
        BlockingQueue<Runnable> q = switch (kind) {
            case "linked" -> new LinkedBlockingQueue<>();
            case "array" -> new ArrayBlockingQueue<>(100);
            case "linked100" -> new LinkedBlockingQueue<>(100);
            case "sync" -> new SynchronousQueue<>();
            default -> throw new IllegalArgumentException(kind);
        };
        String qname = switch (kind) { case "linked" -> "无界队列 LinkedBlockingQueue()"; case "array" -> "有界队列 ArrayBlockingQueue(100)";
            case "linked100" -> "有界队列 LinkedBlockingQueue(100)"; default -> "直接交接 SynchronousQueue"; };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 16, 2, TimeUnit.SECONDS, q);
        pool.prestartAllCoreThreads();
        // 到达节奏：前 2 秒每秒 100 个，第 3 秒每秒 1000 个（补传洪峰），之后 5 秒回到每秒 100 个；每个任务 20 毫秒
        double[][] phases = {{2, 100}, {1, 1000}, {5, 100}};
        int total = 0; for (double[] p : phases) total += (int) (p[0] * p[1]);
        long[] waitNs = new long[total]; Arrays.fill(waitNs, -1);
        AtomicInteger rejected = new AtomicInteger(), finished = new AtomicInteger();
        ConcurrentHashMap<String, LongAdder> afterBurst = new ConcurrentHashMap<>();      // 洪峰之后的任务分别由哪些线程执行
        List<int[]> samples = Collections.synchronizedList(new ArrayList<>());
        long start = System.nanoTime();
        AtomicBoolean stop = new AtomicBoolean();
        Thread sampler = new Thread(() -> {
            long next = start;
            while (!stop.get()) {
                samples.add(new int[]{(int) ((System.nanoTime() - start) / 1_000_000), pool.getPoolSize(), pool.getActiveCount(), pool.getQueue().size(), rejected.get(), finished.get()});
                next += 100_000_000L; LockSupport.parkNanos(next - System.nanoTime());
            }
        }, "sampler");
        sampler.setDaemon(true); sampler.start();
        int id = 0; long due = start;
        for (double[] p : phases) {
            long gap = (long) (1e9 / p[1]); int count = (int) (p[0] * p[1]);
            for (int i = 0; i < count; i++, id++) {
                long wait = due - System.nanoTime(); if (wait > 0) LockSupport.parkNanos(wait);
                int me = id; long submitted = System.nanoTime();
                boolean late = me >= 1200;                                 // 第 3 秒之后提交的
                try { pool.execute(() -> { waitNs[me] = System.nanoTime() - submitted;
                    if (late) afterBurst.computeIfAbsent(Thread.currentThread().getName(), k -> new LongAdder()).increment();
                    sleep(20); finished.incrementAndGet(); }); }
                catch (RejectedExecutionException e) { rejected.incrementAndGet(); }
                due += gap;
            }
        }
        while (finished.get() + rejected.get() < total) sleep(20);
        sleep(3000);                                                     // 等空闲线程被回收（空闲 2 秒）
        stop.set(true); sampler.join();
        long[] w = Arrays.stream(waitNs).filter(x -> x >= 0).sorted().toArray();
        int maxPool = 0, maxQueue = 0, backToCore = -1, emptyAt = -1;
        for (int[] s : samples) { maxPool = Math.max(maxPool, s[1]); maxQueue = Math.max(maxQueue, s[3]); if (emptyAt < 0 && s[0] >= 3000 && s[3] <= 2) emptyAt = s[0]; }
        for (int i = samples.size() - 1; i >= 0 && samples.get(i)[1] <= 4; i--) backToCore = samples.get(i)[0];
        System.out.println("  " + qname + "，核心 4、最大 16、空闲 2 秒回收；共 " + total + " 个任务，每个 20 毫秒");
        System.out.println("    时刻(秒)  线程数  在忙  队列里  累计拒绝  累计完成");
        for (int[] s : samples) if (s[0] % 500 < 100) System.out.printf("    %6.1f   %5d  %4d  %6d  %8d  %8d%n", s[0] / 1000.0, s[1], s[2], s[3], s[4], s[5]);
        System.out.printf("    小结：线程数最多 %d，队列最长 %d，拒绝 %d 个；等待时间（提交到开始执行）中位数 %.0f 毫秒、99%% 分位 %.0f 毫秒、最长 %.0f 毫秒；"
                        + "%n    洪峰在第 3 秒结束，队列在第 %.1f 秒清空；最后一个任务在第 8 秒到达，%s%n",
                maxPool, maxQueue, rejected.get(), ms(pct(w, 0.5)), ms(pct(w, 0.99)), ms(w[w.length - 1]),
                emptyAt / 1000.0, maxPool == 4 ? "线程数从头到尾都是 4" : "线程数在第 " + (backToCore < 0 ? "?" : String.format("%.1f", backToCore / 1000.0)) + " 秒回到 4");
        long most = 0, least = Long.MAX_VALUE; for (LongAdder v : afterBurst.values()) { most = Math.max(most, v.sum()); least = Math.min(least, v.sum()); }
        System.out.printf("    洪峰之后提交的 500 个任务（每秒 100 个）分给了 %d 个线程：做得最多的 %d 个，最少的 %d 个%n", afterBurst.size(), most, least);
        try (PrintWriter out = new PrintWriter("burst-" + kind + ".json", "UTF-8")) {     // 给画图用
            StringBuilder sb = new StringBuilder("{\"kind\":\"" + kind + "\",\"rejected\":" + rejected.get() + ",\"p50\":" + ms(pct(w, 0.5)) + ",\"p99\":" + ms(pct(w, 0.99)) + ",\"max\":" + ms(w[w.length - 1]) + ",\"samples\":[");
            for (int i = 0; i < samples.size(); i++) { int[] s = samples.get(i); sb.append(i == 0 ? "" : ",").append("[").append(s[0]).append(",").append(s[1]).append(",").append(s[2]).append(",").append(s[3]).append(",").append(s[4]).append("]"); }
            out.println(sb.append("]}"));
        }
        pool.shutdownNow();
    }

    // ---------- shrink：空闲回收后留下的是谁 ----------
    static List<String> poolThreads(String prefix) {
        List<String> names = new ArrayList<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().startsWith(prefix) && t.isAlive()) names.add(t.getName().substring(t.getName().lastIndexOf('-') + 1));
        names.sort(Comparator.comparingInt(Integer::parseInt));
        return names;
    }
    static void shrink() throws Exception {
        for (int round = 1; round <= 5; round++) {
            ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 6, 500, TimeUnit.MILLISECONDS, new SynchronousQueue<>());
            String prefix = "pool-" + round + "-thread-";
            CountDownLatch done = new CountDownLatch(6);
            for (int i = 0; i < 6; i++) pool.execute(() -> { sleep(100); done.countDown(); });
            done.await();
            int peak = pool.getPoolSize();
            sleep(1200);
            System.out.printf("  第 %d 轮：核心 2、最大 6，6 个任务同时到，线程数到 %d；空闲 1.2 秒后线程数 %d，留下的是 %d 个线程里的第 %s 个%n",
                    round, peak, pool.getPoolSize(), peak, String.join("、", poolThreads(prefix)));
            if (round == 5) {
                pool.allowCoreThreadTimeOut(true);
                sleep(1200);
                System.out.println("  allowCoreThreadTimeOut(true) 之后再空闲 1.2 秒：线程数 " + pool.getPoolSize());
            }
            pool.shutdownNow();
        }
    }

    // ---------- exception：任务抛了异常 ----------
    static void exception() throws Exception {
        System.out.println("  (1) execute：核心 2 的线程池，依次交 4 个会抛异常的任务（下面夹着的堆栈是 JVM 打到标准错误的）");
        ThreadPoolExecutor p1 = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        for (int k = 1; k <= 4; k++) {
            int id = k;
            p1.execute(() -> { System.out.println("    任务 " + id + " 由 " + Thread.currentThread().getName() + " 执行，随后抛出异常"); System.out.flush();
                throw new IllegalStateException("读数校验失败 #" + id); });
            sleep(150); System.err.flush();
        }
        System.out.println("    之后：" + p1.toString().replaceAll(".*\\[", "[") + "，还活着的线程：第 " + String.join("、", poolThreads("pool-1-thread-")) + " 个");
        p1.shutdownNow();

        System.out.println("  (2) submit：同样 4 个任务");
        ThreadPoolExecutor p2 = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        List<Future<?>> fs = new ArrayList<>();
        for (int k = 1; k <= 4; k++) {
            int id = k;
            fs.add(p2.submit(() -> { System.out.println("    任务 " + id + " 由 " + Thread.currentThread().getName() + " 执行，随后抛出异常"); System.out.flush();
                throw new IllegalStateException("读数校验失败 #" + id); }));
            sleep(150);
        }
        System.out.println("    之后：还活着的线程：第 " + String.join("、", poolThreads("pool-2-thread-")) + " 个；标准错误里没有任何输出");
        try { fs.get(0).get(); } catch (ExecutionException e) { System.out.println("    对第 1 个任务的 Future 调 get()：" + e.getClass().getSimpleName() + "，原因是 " + e.getCause()); }
        System.out.println("    第 2 个任务的 Future：isDone() = " + fs.get(1).isDone() + "；不去 get()，这个异常就没有人知道");
        p2.shutdownNow();

        System.out.println("  (3) 在线程池上加钩子 afterExecute(任务, 异常)");
        ThreadPoolExecutor p3 = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                r -> { Thread t = new Thread(r, "recv-worker"); t.setUncaughtExceptionHandler((th, e) -> System.out.println("    未捕获异常处理器收到：线程 " + th.getName() + "，" + e)); return t; }) {
            @Override protected void afterExecute(Runnable r, Throwable t) {
                String inside = null;
                if (t == null && r instanceof Future<?> f && f.isDone()) {
                    try { f.get(); } catch (ExecutionException e) { inside = String.valueOf(e.getCause()); } catch (Exception e) { inside = e.toString(); }
                }
                System.out.println("    afterExecute：第二个参数 = " + t + (inside != null ? "；从 Future 里取出来的异常 = " + inside : ""));
            }
        };
        p3.execute(() -> { throw new IllegalStateException("execute 的任务失败"); });
        sleep(150);
        p3.submit(() -> { throw new IllegalStateException("submit 的任务失败"); });
        sleep(150);
        p3.shutdownNow();

        System.out.println("  (4) 定时线程池上的 execute");
        ScheduledThreadPoolExecutor p4 = new ScheduledThreadPoolExecutor(1);
        String[] who = new String[1];
        p4.execute(() -> { who[0] = Thread.currentThread().getName(); System.out.println("    任务由 " + who[0] + " 执行，随后抛出异常"); System.out.flush(); throw new IllegalStateException("定时线程池里的失败"); });
        sleep(200); System.err.flush();
        String prefix = who[0].substring(0, who[0].lastIndexOf('-') + 1);
        System.out.println("    之后：还活着的线程：第 " + String.join("、", poolThreads(prefix)) + " 个；标准错误里没有输出（任务被包成了 Future）");
        p4.shutdownNow();
    }

    // ---------- sched：定时线程池 ----------
    static String offsets(List<Long> starts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < starts.size(); i++) sb.append(i == 0 ? "" : "、").append(Math.round((starts.get(i) - starts.get(0)) / 1e6));
        return sb.toString();
    }
    static void sched() throws Exception {
        int[] cost = {20, 20, 250, 20, 20, 20, 20, 20};                  // 第 3 次执行特别慢
        for (boolean fixedRate : new boolean[]{true, false}) {
            ScheduledThreadPoolExecutor s = new ScheduledThreadPoolExecutor(1);
            List<Long> starts = Collections.synchronizedList(new ArrayList<>());
            CountDownLatch done = new CountDownLatch(cost.length);
            Runnable job = () -> { int k = starts.size(); starts.add(System.nanoTime()); if (k < cost.length) { sleep(cost[k]); done.countDown(); } };
            if (fixedRate) s.scheduleAtFixedRate(job, 0, 100, TimeUnit.MILLISECONDS); else s.scheduleWithFixedDelay(job, 0, 100, TimeUnit.MILLISECONDS);
            done.await(); s.shutdownNow();
            System.out.printf("  %s 100 毫秒；每次执行耗时 20 毫秒，第 3 次 250 毫秒。各次开始的时刻（毫秒）：%s%n",
                    fixedRate ? "scheduleAtFixedRate，周期" : "scheduleWithFixedDelay，间隔", offsets(new ArrayList<>(starts).subList(0, cost.length)));
        }
        // 周期任务抛异常
        ScheduledThreadPoolExecutor s = new ScheduledThreadPoolExecutor(1);
        AtomicInteger runs = new AtomicInteger();
        ScheduledFuture<?> f = s.scheduleAtFixedRate(() -> { int k = runs.incrementAndGet(); if (k == 3) throw new IllegalStateException("第 3 次执行失败"); }, 0, 100, TimeUnit.MILLISECONDS);
        sleep(1000); System.err.flush();
        System.out.printf("  周期 100 毫秒的任务在第 3 次执行时抛异常：1 秒后一共执行了 %d 次；标准错误里没有输出；isDone() = %b；线程池 %s%n",
                runs.get(), f.isDone(), s.toString().replaceAll(".*\\[", "["));
        try { f.get(); } catch (ExecutionException e) { System.out.println("    对它的 ScheduledFuture 调 get()：" + e.getClass().getSimpleName() + "，原因是 " + e.getCause()); }
        s.shutdownNow();
        // 一个慢任务拖住同一个线程上的别的定时任务
        for (int threads : new int[]{1, 2}) {
            ScheduledThreadPoolExecutor h = new ScheduledThreadPoolExecutor(threads);
            List<Long> beats = Collections.synchronizedList(new ArrayList<>());
            long t0 = System.nanoTime();
            h.scheduleAtFixedRate(() -> beats.add(System.nanoTime()), 0, 100, TimeUnit.MILLISECONDS);
            h.schedule(() -> sleep(600), 250, TimeUnit.MILLISECONDS);
            sleep(1250); h.shutdownNow();
            long maxGap = 0; List<Long> b = new ArrayList<>(beats);
            for (int i = 1; i < b.size(); i++) maxGap = Math.max(maxGap, b.get(i) - b.get(i - 1));
            StringBuilder sb = new StringBuilder(); for (int i = 0; i < b.size(); i++) sb.append(i == 0 ? "" : "、").append(Math.round((b.get(i) - t0) / 1e6));
            System.out.printf("  %d 个线程的定时线程池：每 100 毫秒一次的心跳，外加第 250 毫秒开始的一个 600 毫秒的任务。心跳的时刻：%s（最长间隔 %.0f 毫秒）%n", threads, sb, maxGap / 1e6);
        }
        // 它的队列与最大线程数
        ScheduledThreadPoolExecutor q = new ScheduledThreadPoolExecutor(2);
        System.out.printf("  定时线程池(2)：getMaximumPoolSize() = %d，队列是 %s%n", q.getMaximumPoolSize(), q.getQueue().getClass().getSimpleName());
        List<ScheduledFuture<?>> pending = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) pending.add(q.schedule(() -> { }, 1, TimeUnit.HOURS));
        for (ScheduledFuture<?> p : pending) p.cancel(false);
        int left = q.getQueue().size();
        q.shutdownNow();
        ScheduledThreadPoolExecutor q2 = new ScheduledThreadPoolExecutor(2);
        q2.setRemoveOnCancelPolicy(true);
        pending.clear();
        for (int i = 0; i < 10_000; i++) pending.add(q2.schedule(() -> { }, 1, TimeUnit.HOURS));
        for (ScheduledFuture<?> p : pending) p.cancel(false);
        System.out.printf("  排 1 万个一小时后才执行的任务，再全部取消：队列里还有 %d 个；先 setRemoveOnCancelPolicy(true) 再做同样的事：队列里还有 %d 个%n",
                left, q2.getQueue().size());
        q2.shutdownNow();
    }

    // ---------- reject：拒绝时的异常信息 ----------
    static void reject() throws Exception {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 2, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(2));
        CountDownLatch gate = new CountDownLatch(1);
        for (int k = 1; k <= 5; k++) {
            try { pool.execute(() -> { try { gate.await(); } catch (InterruptedException e) { } }); }
            catch (RejectedExecutionException e) { System.out.println("  第 " + k + " 个任务：" + e.getClass().getName() + "\n    " + e.getMessage().replaceAll("@[0-9a-f]+", "@…")); }
        }
        System.out.println("  线程池的 toString()：" + pool.toString().replaceAll("@[0-9a-f]+", "@…"));
        gate.countDown(); pool.shutdownNow();
    }

    // ---------- dump：给 jstack 用 ----------
    static ThreadFactory named(String prefix) { AtomicInteger n = new AtomicInteger(); return r -> new Thread(r, prefix + "-" + n.incrementAndGet()); }
    static void dump() throws Exception {
        ThreadPoolExecutor fixed = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), named("recv-worker"));
        fixed.prestartAllCoreThreads();                                  // 两个空闲的核心线程
        ThreadPoolExecutor elastic = new ThreadPoolExecutor(0, 8, 60, TimeUnit.SECONDS, new SynchronousQueue<>(), named("notify-worker"));
        elastic.submit(() -> { }).get();                                 // 一个做完了任务、等着超时回收的线程
        ThreadPoolExecutor busy = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(10), named("ingest-worker"));
        busy.execute(() -> sleep(60_000));                               // 一个正在执行任务的线程
        for (int i = 0; i < 3; i++) busy.execute(() -> { });
        ExecutorService anonymous = Executors.newFixedThreadPool(1);     // 没起名字的线程池
        anonymous.submit(() -> { }).get();
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, named("flush-timer"));
        timer.scheduleAtFixedRate(() -> { }, 1, 1, TimeUnit.HOURS);      // 一个等下一次触发的定时线程
        sleep(300);
        System.out.println("  ingest 线程池：" + busy.toString().replaceAll(".*\\[", "["));
        System.out.println("READY pid=" + ProcessHandle.current().pid()); System.out.flush();
        sleep(Long.getLong("hold", 15) * 1000);
    }
}
