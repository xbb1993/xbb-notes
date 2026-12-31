import java.io.*;
import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/**
 * 专题 14 的实验程序：隔离、ThreadLocal、中断与停机（JDK 17）。所有名称和数据都是虚构的。
 *   java IsoExp.java 模式 [参数]
 *   slow shared|pools|sem|sem-blocking   一个依赖变慢，对另一个接口的影响
 *   mix | mixfix                         线程本地变量串数据 / 用完清理
 *   leak static|dropped|remove           线程本地变量占住的内存
 *   table                                线程身上那张表里有什么（要加 --add-opens java.base/java.lang=ALL-UNNAMED）
 *   pass                                 跨线程传递上下文的几种写法
 *   interrupt                            中断对几种任务的效果
 *   shutdown                             shutdown 与 shutdownNow
 *   serve none|hook|hook-short 文件       收到终止信号时排队任务的去向（由脚本发信号）
 */
public class IsoExp {
    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
    static double ms(long ns) { return ns / 1e6; }
    static ThreadFactory named(String prefix) {
        AtomicInteger seq = new AtomicInteger();
        return r -> { Thread t = new Thread(r, prefix + "-" + seq.incrementAndGet()); t.setDaemon(true); return t; };
    }
    static ThreadPoolExecutor pool(String name, int n, int cap) {
        return new ThreadPoolExecutor(n, n, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(cap), named(name));
    }

    // ---------- slow：两个接口，一个的下游变慢 ----------
    // 最新读数：查本地缓存，5 毫秒，每秒 200 个；历史曲线：查历史库，平时 20 毫秒、每秒 40 个。第 2～6 秒历史库变慢到 3 秒
    static class Stat { final AtomicInteger sent = new AtomicInteger(), ok = new AtomicInteger(), late = new AtomicInteger(), rejected = new AtomicInteger(); final ConcurrentLinkedQueue<Double> lat = new ConcurrentLinkedQueue<>(); }
    static void slow(String mode) throws Exception {
        final int secs = 10; final double limit = 200;
        Stat[] latest = new Stat[secs], hist = new Stat[secs];
        for (int i = 0; i < secs; i++) { latest[i] = new Stat(); hist[i] = new Stat(); }
        ThreadPoolExecutor main = pool("req-worker", mode.equals("pools") ? 8 : 16, 100);
        ThreadPoolExecutor histPool = mode.equals("pools") ? pool("history-worker", 8, 20) : main;
        Semaphore permits = new Semaphore(8);
        int[] busyMax = new int[secs];
        long t0 = System.nanoTime();
        ScheduledThreadPoolExecutor gen = new ScheduledThreadPoolExecutor(2, named("client"));
        LongSupplier now = () -> (System.nanoTime() - t0) / 1_000_000;
        Consumer<Object[]> submit = o -> {
            Stat[] st = (Stat[]) o[0]; ThreadPoolExecutor p = (ThreadPoolExecutor) o[1]; Runnable body = (Runnable) o[2];
            int s = (int) (now.getAsLong() / 1000); if (s >= secs) return;
            st[s].sent.incrementAndGet(); long at = System.nanoTime();
            try {
                p.execute(() -> {
                    try { body.run(); } catch (RejectedExecutionException e) { st[s].rejected.incrementAndGet(); return; }
                    double d = ms(System.nanoTime() - at); st[s].lat.add(d);
                    if (d <= limit) st[s].ok.incrementAndGet(); else st[s].late.incrementAndGet();
                });
            } catch (RejectedExecutionException e) { st[s].rejected.incrementAndGet(); }
        };
        Runnable latestBody = () -> sleep(5);
        Runnable query = () -> { long t = now.getAsLong(); sleep(t >= 2000 && t < 6000 ? 3000 : 20); };
        Runnable histBody = switch (mode) {
            case "sem" -> () -> { if (!permits.tryAcquire()) throw new RejectedExecutionException(); try { query.run(); } finally { permits.release(); } };
            case "sem-blocking" -> () -> { permits.acquireUninterruptibly(); try { query.run(); } finally { permits.release(); } };
            default -> query;
        };
        gen.scheduleAtFixedRate(() -> submit.accept(new Object[]{latest, main, latestBody}), 0, 5, TimeUnit.MILLISECONDS);
        gen.scheduleAtFixedRate(() -> submit.accept(new Object[]{hist, histPool, histBody}), 0, 25, TimeUnit.MILLISECONDS);
        while (now.getAsLong() < secs * 1000L) { int s = (int) (now.getAsLong() / 1000); if (s < secs) busyMax[s] = Math.max(busyMax[s], main.getActiveCount()); sleep(20); }
        gen.shutdownNow(); sleep(3300);
        String title = switch (mode) {
            case "shared" -> "两个接口共用一个 16 线程的池（队列 100）";
            case "pools" -> "各用各的池：最新读数 8 线程（队列 100），历史曲线 8 线程（队列 20）";
            case "sem" -> "共用 16 线程的池，历史曲线先拿信号量（8 个名额），拿不到立刻失败";
            default -> "共用 16 线程的池，历史曲线先拿信号量（8 个名额），拿不到就等";
        };
        System.out.println("  " + title + "；历史库在第 2～6 秒变慢到 3 秒");
        System.out.println("    到达的那一秒   最新读数：发出 200 毫秒内 超时 拒绝 | 历史曲线：发出 200 毫秒内 超时 拒绝 | 主线程池最多在忙");
        int bad = 0, total = 0;
        for (int i = 0; i < secs; i++) {
            System.out.printf("    第 %2d 秒 %21d %8d %5d %4d | %14d %8d %5d %4d | %5d%n", i, latest[i].sent.get(), latest[i].ok.get(), latest[i].late.get(), latest[i].rejected.get(),
                    hist[i].sent.get(), hist[i].ok.get(), hist[i].late.get(), hist[i].rejected.get(), busyMax[i]);
            if (i >= 2 && i < 9) { bad += latest[i].sent.get() - latest[i].ok.get(); total += latest[i].sent.get(); }
        }
        int ok = 0, all = 0; for (Stat s : latest) { ok += s.ok.get(); all += s.sent.get(); }
        System.out.printf("    最新读数全程按时 %d / %d（%.0f%%）；第 2～8 秒里失败 %d / %d（%.0f%%）%n", ok, all, 100.0 * ok / all, bad, total, 100.0 * bad / total);
        System.exit(0);
    }

    // ---------- mix：串数据 ----------
    static final ThreadLocal<String> TENANT = new ThreadLocal<>();
    static void handle(int reqNo, String header, boolean clean) {
        try {
            if (header != null) TENANT.set(header);
            System.out.printf("    请求 %d（自己带的园区：%s）由 %s 处理，代码读到的园区：%s%n", reqNo, header == null ? "没带" : header, Thread.currentThread().getName(), TENANT.get());
        } finally { if (clean) TENANT.remove(); }
    }
    static void mix(boolean clean) throws Exception {
        ThreadPoolExecutor p = pool("req-worker", 2, 100);
        String[] headers = {"A 园区", "B 园区", null, null, "C 园区", null};
        for (int i = 0; i < headers.length; i++) { int n = i + 1; String h = headers[i]; p.submit(() -> handle(n, h, clean)).get(); }
        System.exit(0);
    }

    // ---------- leak：占住的内存 ----------
    static long usedAfterGc() { for (int i = 0; i < 3; i++) { System.gc(); sleep(100); } Runtime r = Runtime.getRuntime(); return (r.totalMemory() - r.freeMemory()) / 1024 / 1024; }
    static final ThreadLocal<byte[]> BUF = new ThreadLocal<>();
    static void leak(String mode) throws Exception {
        int n = 100; ThreadPoolExecutor p = pool("req-worker", n, 1000); p.prestartAllCoreThreads();
        long base = usedAfterGc();
        ThreadLocal<byte[]> local = mode.equals("static") || mode.equals("remove") ? BUF : new ThreadLocal<>();
        CountDownLatch in = new CountDownLatch(n), done = new CountDownLatch(n);
        submitAll(p, n, local, mode.equals("remove"), in, done); done.await();
        local = null; sleep(200);
        System.out.printf("  %s：%d 个线程各放过一个 1 MB 的数组，任务全部结束后，回收完堆里多了 %d MB%n",
                switch (mode) { case "static" -> "静态的 ThreadLocal，不清理"; case "dropped" -> "ThreadLocal 对象本身已经没人引用，不清理"; default -> "静态的 ThreadLocal，用完 remove()"; }, n, usedAfterGc() - base);
        if (mode.equals("dropped")) {
            for (int more : new int[]{1, 8, 16, 32}) {
                CountDownLatch in2 = new CountDownLatch(n), d2 = new CountDownLatch(n);
                for (int i = 0; i < n; i++) p.execute(() -> { in2.countDown(); await(in2); for (int k = 0; k < more; k++) new ThreadLocal<Integer>().set(k); d2.countDown(); });
                d2.await(); System.out.printf("    每个线程再往别的 %d 个 ThreadLocal 里各放一个值之后：还多 %d MB%n", more, usedAfterGc() - base);
            }
        }
        System.exit(0);
    }
    static void await(CountDownLatch l) { try { l.await(); } catch (InterruptedException e) { throw new RuntimeException(e); } }
    static void submitAll(ThreadPoolExecutor p, int n, ThreadLocal<byte[]> tl, boolean clean, CountDownLatch in, CountDownLatch done) {
        for (int i = 0; i < n; i++) p.execute(() -> { in.countDown(); await(in); tl.set(new byte[1024 * 1024 - 64]); if (clean) tl.remove(); done.countDown(); });
    }

    // ---------- table：线程身上那张表 ----------
    static void table() throws Exception {
        Thread t = new Thread(() -> {
            try {
                ThreadLocal<String> tenant = new ThreadLocal<>(), trace = new ThreadLocal<>(), temp = new ThreadLocal<>();
                tenant.set("A 园区"); trace.set("trace-0001"); temp.set("临时的一批读数");
                dump("三个变量都还有人引用", Map.of(tenant, "tenant", trace, "trace", temp, "temp"));
                temp = null; System.gc(); sleep(200);
                dump("变量 temp 置空并回收之后", Map.of(tenant, "tenant", trace, "trace"));
                tenant.remove(); dump("对 tenant 调用 remove() 之后", Map.of(tenant, "tenant", trace, "trace"));
                Reference.reachabilityFence(trace);
            } catch (Exception e) { e.printStackTrace(); }
        }, "req-worker-1");
        t.start(); t.join();
    }
    static void dump(String when, Map<ThreadLocal<?>, String> names) throws Exception {
        Field f = Thread.class.getDeclaredField("threadLocals"); f.setAccessible(true);
        Object map = f.get(Thread.currentThread());
        Field tf = map.getClass().getDeclaredField("table"); tf.setAccessible(true);
        Object[] tab = (Object[]) tf.get(map);
        System.out.println("  " + when + "（表长 " + tab.length + "）：");
        for (int i = 0; i < tab.length; i++) {
            if (tab[i] == null) continue;
            Object k = ((Reference<?>) tab[i]).get(); Field vf = tab[i].getClass().getDeclaredField("value"); vf.setAccessible(true); Object v = vf.get(tab[i]);
            if (k != null && !names.containsKey(k)) continue;      // JDK 自己用的变量，不打印
            if (k == null && !(v instanceof String)) continue;
            System.out.printf("    第 %2d 格  键 = %-8s 值 = %s%n", i, k == null ? "null" : names.get(k), v);
        }
    }

    // ---------- pass：跨线程传递 ----------
    static final InheritableThreadLocal<String> INHERIT = new InheritableThreadLocal<>();
    static Runnable wrap(Runnable r) {                         // 提交时抓取，执行时放上，执行完还原
        String captured = TENANT.get();
        return () -> {
            String before = TENANT.get();
            if (captured == null) TENANT.remove(); else TENANT.set(captured);
            try { r.run(); } finally { if (before == null) TENANT.remove(); else TENANT.set(before); }
        };
    }
    static Runnable wrapRemove(Runnable r) { String captured = TENANT.get(); return () -> { TENANT.set(captured); try { r.run(); } finally { TENANT.remove(); } }; }
    static void pass() throws Exception {
        ThreadPoolExecutor p = pool("child-worker", 1, 10);
        TENANT.set("A 园区"); INHERIT.set("A 园区");
        p.submit(() -> System.out.println("  第 1 个任务（提交者在 A 园区）：ThreadLocal 读到 " + TENANT.get() + "，InheritableThreadLocal 读到 " + INHERIT.get())).get();
        TENANT.set("B 园区"); INHERIT.set("B 园区");
        p.submit(() -> System.out.println("  第 2 个任务（提交者在 B 园区）：ThreadLocal 读到 " + TENANT.get() + "，InheritableThreadLocal 读到 " + INHERIT.get())).get();
        p.submit(wrap(() -> System.out.println("  包装后提交（提交者在 B 园区）：ThreadLocal 读到 " + TENANT.get()))).get();
        p.submit(() -> System.out.println("  随后一个没有包装的任务：ThreadLocal 读到 " + TENANT.get())).get();
        ThreadPoolExecutor full = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new SynchronousQueue<>(), named("busy-worker"), new ThreadPoolExecutor.CallerRunsPolicy());
        full.execute(() -> sleep(500)); sleep(50);
        full.execute(wrapRemove(() -> System.out.println("  CallerRunsPolicy，任务由 " + Thread.currentThread().getName() + " 执行，包装在最后 remove()")));
        System.out.println("    提交者自己接着读：" + TENANT.get());
        TENANT.set("B 园区");
        full.execute(wrap(() -> System.out.println("  CallerRunsPolicy，任务由 " + Thread.currentThread().getName() + " 执行，包装在最后还原旧值")));
        System.out.println("    提交者自己接着读：" + TENANT.get());
        System.exit(0);
    }

    // ---------- interrupt ----------
    static volatile long sink;
    static void one(String name, Runnable body, Runnable extra) throws Exception {
        long[] end = new long[1]; Thread t = new Thread(() -> { body.run(); end[0] = System.nanoTime(); }, "worker"); t.setDaemon(true); t.start(); sleep(200);
        long t0 = System.nanoTime(); t.interrupt(); t.join(1000);
        System.out.printf("  %s：%s%n", name, t.isAlive() ? "1 秒后仍在运行，状态 " + t.getState() + "，中断标志 " + t.isInterrupted() : String.format("%.1f 毫秒后结束", ms(end[0] - t0)));
        if (extra != null) { long t1 = System.nanoTime(); extra.run(); t.join(1000); System.out.printf("    %s%n", t.isAlive() ? "仍在运行" : String.format("关闭 socket 之后 %.1f 毫秒结束", ms(end[0] - t1))); }
    }
    static void interrupt() throws Exception {
        one("在 sleep 里等，收到中断异常就返回", () -> { try { Thread.sleep(60_000); } catch (InterruptedException e) { } }, null);
        one("在阻塞队列上 take，收到中断异常就返回", () -> { try { new LinkedBlockingQueue<String>().take(); } catch (InterruptedException e) { } }, null);
        one("循环计算，从不检查中断标志", () -> { while (true) sink++; }, null);
        one("循环计算，每轮检查 Thread.currentThread().isInterrupted()", () -> { while (!Thread.currentThread().isInterrupted()) sink++; }, null);
        one("循环里 sleep(50)，把中断异常吞掉接着干", () -> { while (true) { try { Thread.sleep(50); } catch (InterruptedException e) { } } }, null);
        ServerSocket ss = new ServerSocket(0); Socket s = new Socket("127.0.0.1", ss.getLocalPort());
        one("在 socket 上阻塞地读（传统 IO）", () -> { try { s.getInputStream().read(); } catch (IOException e) { } }, () -> { try { s.close(); } catch (IOException e) { } });
        one("在 synchronized 外面等锁", lockBody(), null);
        System.exit(0);
    }
    static Runnable lockBody() { Object lock = new Object(); Thread h = new Thread(() -> { synchronized (lock) { sleep(60_000); } }); h.setDaemon(true); h.start(); sleep(50); return () -> { synchronized (lock) { sink++; } }; }

    // ---------- shutdown ----------
    static void shutdown() throws Exception {
        for (String how : new String[]{"shutdown", "shutdownNow"}) {
            ThreadPoolExecutor p = pool("ingest-worker", 2, 100); AtomicInteger done = new AtomicInteger(), broken = new AtomicInteger(); List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < 8; i++) fs.add(p.submit(() -> { try { Thread.sleep(300); done.incrementAndGet(); } catch (InterruptedException e) { broken.incrementAndGet(); } }));
            sleep(100); long t0 = System.nanoTime(); List<Runnable> rest = how.equals("shutdown") ? null : p.shutdownNow(); if (rest == null) p.shutdown();
            String again; try { p.execute(() -> { }); again = "接受"; } catch (RejectedExecutionException e) { again = "拒绝"; }
            boolean ended = p.awaitTermination(5, TimeUnit.SECONDS);
            System.out.printf("  %s()：2 个线程、8 个任务，2 个正在执行、6 个在排队时调用。之后再提交：%s；做完 %d 个，被中断 %d 个，退回来 %s；awaitTermination 返回 %s，用了 %.0f 毫秒%n",
                    how, again, done.get(), broken.get(), rest == null ? "0 个" : rest.size() + " 个", ended, ms(System.nanoTime() - t0));
            if (rest != null) {
                Future<?> last = fs.get(7);
                try { last.get(500, TimeUnit.MILLISECONDS); System.out.println("    ?"); } catch (TimeoutException e) { System.out.println("    对退回来的任务的 Future 调 get()：等了 500 毫秒还没有结果，isDone() = " + last.isDone() + "（没有人会再完成它）"); }
                for (Runnable r : rest) ((Future<?>) r).cancel(false);
                try { last.get(500, TimeUnit.MILLISECONDS); } catch (CancellationException e) { System.out.println("    把退回来的任务逐个 cancel 之后：get() 立刻抛 CancellationException"); }
            }
        }
        ThreadPoolExecutor stubborn = pool("ingest-worker", 1, 10); stubborn.execute(() -> { long end = System.nanoTime() + 1_500_000_000L; while (System.nanoTime() < end) sink++; });
        sleep(50); stubborn.shutdownNow();
        System.out.println("  shutdownNow()，任务是一段不理会中断的计算：等 500 毫秒，awaitTermination 返回 " + stubborn.awaitTermination(500, TimeUnit.MILLISECONDS) + "，" + stubborn.toString().replaceAll(".*\\[", "["));
        ScheduledThreadPoolExecutor st = new ScheduledThreadPoolExecutor(1, named("flush-timer")); AtomicInteger per = new AtomicInteger(); AtomicBoolean delayed = new AtomicBoolean();
        st.scheduleAtFixedRate(per::incrementAndGet, 0, 100, TimeUnit.MILLISECONDS); st.schedule(() -> delayed.set(true), 1000, TimeUnit.MILLISECONDS);
        sleep(350); int before = per.get(); long t0 = System.nanoTime(); st.shutdown(); boolean e = st.awaitTermination(5, TimeUnit.SECONDS);
        System.out.printf("  定时线程池 shutdown()：周期任务之前执行了 %d 次，之后又执行 %d 次；排在 1 秒后的一次性任务仍然执行：%s；%.0f 毫秒后终止%n", before, per.get() - before, delayed.get(), ms(System.nanoTime() - t0));
        System.exit(0);
    }

    // ---------- serve：等终止信号 ----------
    static void serve(String mode, String file) throws Exception {
        ThreadPoolExecutor p = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1000), r -> new Thread(r, "ingest-worker"));   // 非守护线程
        AtomicInteger accepted = new AtomicInteger(), done = new AtomicInteger(), refused = new AtomicInteger(); AtomicBoolean stopping = new AtomicBoolean(); Path f = Path.of(file);
        try (OutputStream o = Files.newOutputStream(f)) { }
        Runnable work = () -> { sleepQuiet(100); synchronized (f) { try { Files.writeString(f, "x", StandardOpenOption.APPEND); } catch (IOException e) { throw new UncheckedIOException(e); } } done.incrementAndGet(); };
        if (!mode.equals("none")) Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            long t0 = System.nanoTime(); stopping.set(true);                        // 1. 不再接新的
            p.shutdown();                                                           // 2. 排着队的继续做
            boolean ok = false; long limit = mode.equals("hook") ? 10_000 : 500;
            try { ok = p.awaitTermination(limit, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { }
            List<Runnable> rest = ok ? List.of() : p.shutdownNow();                 // 3. 到了期限还没做完：打断，并把剩下的记下来
            try { if (!ok) p.awaitTermination(200, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { }
            System.out.printf("    停机钩子：等了 %.0f 毫秒，全部做完：%s，没来得及开始的 %d 个%n", ms(System.nanoTime() - t0), ok, rest.size());
            System.out.flush();
        }, "graceful-stop"));
        System.out.println("READY pid=" + ProcessHandle.current().pid()); System.out.flush();
        for (int i = 0; i < 100; i++) { p.execute(work); accepted.incrementAndGet(); }
        System.out.println("    已接受 100 个任务"); System.out.flush();
        Thread.sleep(600_000);
    }
    static void sleepQuiet(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { throw new RuntimeException("被中断"); } }

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "slow" -> slow(a[1]); case "mix" -> mix(false); case "mixfix" -> mix(true); case "leak" -> leak(a[1]); case "table" -> table();
            case "pass" -> pass(); case "interrupt" -> interrupt(); case "shutdown" -> shutdown(); case "serve" -> serve(a[1], a[2]);
            default -> System.out.println("未知模式");
        }
    }
}
