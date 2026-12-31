import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import java.util.stream.*;

/**
 * 专题 15 的实验程序：CompletableFuture 与 ForkJoinPool（JDK 17）。所有名称和数据都是虚构的。
 *   java CfExp.java 模式 [参数]
 *   where                     回调在哪个线程执行
 *   dflt                      默认线程池：并行度、每个任务用的线程、60 个阻塞任务要多久（配合 -XX:ActiveProcessorCount）
 *   starve                    公共池被阻塞任务占满后，并行流变成什么样（-XX:ActiveProcessorCount=4）
 *   fork tpe|fjp              递归拆分的任务：普通线程池与 ForkJoinPool
 *   steal                     长短不一的任务：固定分段与工作窃取
 *   blocker sleep|join        在 ForkJoinPool 里睡眠 / join，池会不会补线程
 *   error                     异常怎样传播、怎样消失
 *   timeout                   超时之后，底层任务还在不在跑；超时后的回调在哪个线程
 *   cancel                    取消
 *   compose                   并行查两个接口：总时限、默认值
 *   load shared|cancel|bulk   持续有请求时，一个接口变慢的影响
 *   cache                     用 CompletableFuture 做"只加载一次"的缓存
 *   tccl 目录                  公共池线程的上下文类加载器
 */
public class CfExp {
    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { throw new RuntimeException("被中断", e); } }
    static double ms(long ns) { return ns / 1e6; }
    static String me() { return Thread.currentThread().getName(); }
    static ThreadPoolExecutor pool(String name, int n, int cap) {
        AtomicInteger seq = new AtomicInteger();
        return new ThreadPoolExecutor(n, n, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(cap), r -> { Thread t = new Thread(r, name + "-" + seq.incrementAndGet()); t.setDaemon(true); return t; });
    }

    // ---------- where ----------
    static void where() {
        ThreadPoolExecutor io = pool("io-worker", 2, 100), biz = pool("biz-worker", 2, 100);
        CompletableFuture<String> slow = CompletableFuture.supplyAsync(() -> { sleep(200); return "位置"; }, io);
        CompletableFuture<Void> r1 = slow.thenAccept(v -> System.out.println("  登记回调时上一步还没完成，thenAccept：在 " + me() + " 执行")); r1.join();
        CompletableFuture<String> fast = CompletableFuture.supplyAsync(() -> "位置", io); sleep(100);
        fast.thenAccept(v -> System.out.println("  登记回调时上一步已经完成，thenAccept：在 " + me() + " 执行")).join();
        CompletableFuture<String> s2 = CompletableFuture.supplyAsync(() -> { sleep(100); return "位置"; }, io);
        s2.thenAcceptAsync(v -> System.out.println("  thenAcceptAsync，不传线程池：在 " + me().replaceAll("Thread-\\d+", "新建的 Thread-N") + " 执行")).join();
        CompletableFuture<String> s3 = CompletableFuture.supplyAsync(() -> { sleep(100); return "位置"; }, io);
        s3.thenAcceptAsync(v -> System.out.println("  thenAcceptAsync，传入 biz-worker 线程池：在 " + me() + " 执行"), biz).join();
        CompletableFuture<String> manual = new CompletableFuture<>();
        CompletableFuture<Void> r = manual.thenAccept(v -> System.out.println("  手工完成的 CompletableFuture：在调用 complete() 的 " + me() + " 执行"));
        Thread t = new Thread(() -> manual.complete("位置"), "net-callback"); t.start(); r.join();
        System.exit(0);
    }

    // ---------- dflt ----------
    static void dflt() {
        Set<String> names = ConcurrentHashMap.newKeySet(); AtomicInteger now = new AtomicInteger(), max = new AtomicInteger(); long t0 = System.nanoTime();
        List<CompletableFuture<Void>> fs = new ArrayList<>();
        for (int i = 0; i < 60; i++) fs.add(CompletableFuture.runAsync(() -> { max.accumulateAndGet(now.incrementAndGet(), Math::max); names.add(me()); sleep(100); now.decrementAndGet(); }));
        CompletableFuture.allOf(fs.toArray(new CompletableFuture[0])).join();
        System.out.printf("  JDK %d，CPU %d 个：公共池并行度 %d；60 个各等 100 毫秒的任务：同时在跑的最多 %d 个，用过 %d 个线程（例如 %s），%.1f 秒做完%n",
                Runtime.version().feature(), Runtime.getRuntime().availableProcessors(), ForkJoinPool.getCommonPoolParallelism(), max.get(), names.size(), names.iterator().next(), ms(System.nanoTime() - t0) / 1000);
    }

    // ---------- starve ----------
    static long burn(long rounds) { long x = 7; for (long i = 0; i < rounds; i++) x = x * 31 + i; return x; }
    static volatile long sink;
    static double stream() { Set<String> used = ConcurrentHashMap.newKeySet(); long t0 = System.nanoTime();
        IntStream.range(0, 80).parallel().forEach(i -> { used.add(me()); sleep(10); }); double t = ms(System.nanoTime() - t0);
        System.out.printf("    并行流处理 80 个各 10 毫秒的元素：%.0f 毫秒，参与的线程 %d 个%n", t, used.size()); return t; }
    static void starve() {
        System.out.println("  公共池并行度 " + ForkJoinPool.getCommonPoolParallelism() + "（加上调用者自己，共 " + (ForkJoinPool.getCommonPoolParallelism() + 1) + " 个线程可用）");
        System.out.println("  公共池空闲时："); stream(); stream();
        for (int i = 0; i < 3; i++) CompletableFuture.runAsync(() -> sleep(5000)); sleep(100);
        System.out.println("  另一处代码用 runAsync 丢进去 3 个各阻塞 5 秒的任务之后："); stream();
        long t0 = System.nanoTime(); CompletableFuture.supplyAsync(() -> 1).join(); System.out.printf("    此时一个什么都不做的 supplyAsync，等了 %.1f 秒才执行%n", ms(System.nanoTime() - t0) / 1000);
        System.exit(0);
    }

    // ---------- fork ----------
    static class Sum extends RecursiveTask<Long> {
        final int[] a; final int lo, hi; Sum(int[] a, int lo, int hi) { this.a = a; this.lo = lo; this.hi = hi; }
        protected Long compute() {
            if (hi - lo <= 1000) { long s = 0; for (int i = lo; i < hi; i++) s += a[i]; return s; }
            int mid = (lo + hi) >>> 1; Sum left = new Sum(a, lo, mid), right = new Sum(a, mid, hi);
            left.fork(); return right.compute() + left.join();
        }
    }
    static long sumTpe(ExecutorService p, int[] a, int lo, int hi) throws Exception {
        if (hi - lo <= 1000) { long s = 0; for (int i = lo; i < hi; i++) s += a[i]; return s; }
        int mid = (lo + hi) >>> 1; Future<Long> left = p.submit(() -> sumTpe(p, a, lo, mid)); long right = sumTpe(p, a, mid, hi); return right + left.get();
    }
    static void fork(String which) throws Exception {
        int[] a = new int[1_000_000]; Arrays.fill(a, 1);
        if (which.equals("fjp")) {
            ForkJoinPool p = new ForkJoinPool(4); long t0 = System.nanoTime(); long s = p.invoke(new Sum(a, 0, a.length));
            System.out.printf("  ForkJoinPool(4)，递归对半拆到 1000 个一段：结果 %d，%.0f 毫秒，池里的线程 %d 个，偷了 %d 次%n", s, ms(System.nanoTime() - t0), p.getPoolSize(), p.getStealCount());
        } else {
            ThreadPoolExecutor p = pool("sum-worker", 4, Integer.MAX_VALUE); Future<Long> f = p.submit(() -> sumTpe(p, a, 0, a.length));
            try { System.out.println("  普通线程池，4 个线程：结果 " + f.get(3, TimeUnit.SECONDS)); }
            catch (TimeoutException e) { System.out.println("  普通线程池，4 个线程，同样的拆法：3 秒后没有结果，" + p.toString().replaceAll(".*\\[", "[")); }
        }
        System.exit(0);
    }

    // ---------- steal ----------
    static class Range extends RecursiveAction {
        final long[] cost; final int lo, hi; Range(long[] c, int lo, int hi) { cost = c; this.lo = lo; this.hi = hi; }
        protected void compute() { if (hi - lo <= 1) { sink = burn(cost[lo]); return; } int m = (lo + hi) >>> 1; invokeAll(new Range(cost, lo, m), new Range(cost, m, hi)); }
    }
    static void steal() throws Exception {
        long t = 0, rounds = 2_000_000; for (int i = 0; i < 20; i++) sink = burn(rounds); t = System.nanoTime(); for (int i = 0; i < 20; i++) sink = burn(rounds); double per = ms(System.nanoTime() - t) / 20; long oneMs = (long) (rounds / per);
        long[] cost = new long[64]; for (int i = 0; i < 64; i++) cost[i] = oneMs * (i < 8 ? 50 : 2);   // 前 8 块表读数特别多：50 毫秒，其余 2 毫秒
        double total = 8 * 50 + 56 * 2;
        for (int round = 0; round < 2; round++) {
            CountDownLatch d = new CountDownLatch(2); long t0 = System.nanoTime(); double[] end = new double[2];
            for (int k = 0; k < 2; k++) { int kk = k; new Thread(() -> { for (int i = kk * 32; i < (kk + 1) * 32; i++) sink = burn(cost[i]); end[kk] = ms(System.nanoTime() - t0); d.countDown(); }).start(); }
            d.await(); if (round == 1) System.out.printf("  2 个线程各分一半（前 32 块、后 32 块）：%.0f 毫秒和 %.0f 毫秒做完，整体 %.0f 毫秒%n", end[0], end[1], Math.max(end[0], end[1]));
            ForkJoinPool p = new ForkJoinPool(2); long t1 = System.nanoTime(); p.invoke(new Range(cost, 0, 64)); double all = ms(System.nanoTime() - t1);
            if (round == 1) System.out.printf("  ForkJoinPool(2)，递归对半拆：整体 %.0f 毫秒，偷了 %d 次（总工作量约 %.0f 毫秒，2 个核理想是 %.0f 毫秒）%n", all, p.getStealCount(), total, total / 2);
        }
        System.exit(0);
    }

    // ---------- blocker ----------
    static void blocker(String how) {
        ForkJoinPool p = new ForkJoinPool(4); CompletableFuture<String> gate = new CompletableFuture<>(); AtomicInteger started = new AtomicInteger();
        for (int i = 0; i < 20; i++) p.execute(() -> { started.incrementAndGet(); if (how.equals("sleep")) sleep(2000); else gate.join(); });
        sleep(1000);
        System.out.printf("  ForkJoinPool(4) 里放 20 个任务，每个都在 %s：1 秒后池里有 %d 个线程，已经开始 %d 个任务%n", how.equals("sleep") ? "Thread.sleep(2000)" : "另一个 CompletableFuture 的 join() 上等", p.getPoolSize(), started.get());
        gate.complete("x"); System.exit(0);
    }

    // ---------- error ----------
    static String brief(Throwable t) { return t.getClass().getSimpleName() + (t.getCause() != null ? "（原因：" + t.getCause().getClass().getSimpleName() + "：" + t.getCause().getMessage() + "）" : "：" + t.getMessage()); }
    static void error() throws Exception {
        ThreadPoolExecutor io = pool("io-worker", 4, 100); Supplier<String> bad = () -> { sleep(50); throw new IllegalStateException("位置接口返回 500"); };
        CompletableFuture<String> f = CompletableFuture.supplyAsync(bad, io); sleep(150);
        System.out.println("  没有人取结果：标准错误里没有输出；isCompletedExceptionally() = " + f.isCompletedExceptionally());
        try { f.join(); } catch (Exception e) { System.out.println("  join() 抛出：" + brief(e)); }
        try { f.get(); } catch (Exception e) { System.out.println("  get()  抛出：" + brief(e)); }
        AtomicInteger ran = new AtomicInteger();
        String r = CompletableFuture.supplyAsync(bad, io).thenApply(v -> { ran.incrementAndGet(); return v + "1"; }).thenApply(v -> { ran.incrementAndGet(); return v + "2"; })
                .exceptionally(e -> "默认位置").thenApply(v -> v + "（继续往下）").join();
        System.out.println("  出错之后的两步 thenApply 执行了 " + ran.get() + " 步，exceptionally 接住后结果：" + r);
        CompletableFuture<String> src = new CompletableFuture<>(); src.completeExceptionally(new IllegalStateException("位置接口返回 500"));
        src.exceptionally(e -> { System.out.println("  exceptionally 直接挂在出错的那一步上，且异常由 completeExceptionally 放入：收到 " + brief(e)); return ""; });
        CompletableFuture<String> s = CompletableFuture.supplyAsync(bad, io);
        s.exceptionally(e -> { System.out.println("  exceptionally 挂在 supplyAsync 上：收到 " + brief(e)); return ""; }).join();
        CompletableFuture<String> a = CompletableFuture.supplyAsync(() -> { throw new IllegalStateException("位置接口立刻失败"); }, io), b = CompletableFuture.supplyAsync(() -> { sleep(400); return "档案"; }, io);
        long t0 = System.nanoTime(); try { CompletableFuture.allOf(a, b).join(); } catch (CompletionException e) { System.out.printf("  allOf：一个立刻失败、一个要 400 毫秒，join() 在 %.0f 毫秒后才抛出 %s%n", ms(System.nanoTime() - t0), brief(e)); }
        t0 = System.nanoTime(); CompletableFuture<String> x = CompletableFuture.supplyAsync(() -> { throw new IllegalStateException("主库失败"); }, io), y = CompletableFuture.supplyAsync(() -> { sleep(100); return "备库结果"; }, io);
        try { System.out.println("  anyOf：" + CompletableFuture.anyOf(x, y).join()); } catch (CompletionException e) { System.out.println("  anyOf：一个先失败、一个 100 毫秒后成功，得到的是失败：" + brief(e)); }
        System.exit(0);
    }

    // ---------- timeout ----------
    static void timeout() throws Exception {
        ThreadPoolExecutor io = pool("io-worker", 4, 100); AtomicLong end = new AtomicLong(); long t0 = System.nanoTime();
        CompletableFuture<String> f = CompletableFuture.supplyAsync(() -> { sleep(1000); end.set(System.nanoTime()); return "位置"; }, io).orTimeout(200, TimeUnit.MILLISECONDS);
        try { f.join(); } catch (CompletionException e) { System.out.printf("  orTimeout(200 毫秒)：%.0f 毫秒后 join() 抛出 %s；这时线程池里在忙的线程 %d 个%n", ms(System.nanoTime() - t0), brief(e), io.getActiveCount()); }
        sleep(1000); System.out.printf("    底层任务在第 %.0f 毫秒照常做完，结果被丢弃%n", ms(end.get() - t0));
        String v = CompletableFuture.supplyAsync(() -> { sleep(1000); return "位置"; }, io).completeOnTimeout("默认位置", 200, TimeUnit.MILLISECONDS)
                .thenApply(x -> x + "；超时之后的 thenApply 在 " + me() + " 执行").join(); System.out.println("  completeOnTimeout(默认值, 200 毫秒)：" + v);
        long t1 = System.nanoTime(); AtomicLong other = new AtomicLong();
        new CompletableFuture<String>().completeOnTimeout("x", 100, TimeUnit.MILLISECONDS).thenAccept(x -> sleep(1000));      // 回调里做了 1 秒的事
        CompletableFuture<Void> second = new CompletableFuture<String>().completeOnTimeout("y", 200, TimeUnit.MILLISECONDS).thenAccept(x -> other.set(System.nanoTime())); second.join();
        System.out.printf("  另一处超时后的回调做了 1 秒的事：这边设的 200 毫秒超时，第 %.0f 毫秒才触发%n", ms(other.get() - t1));
        System.exit(0);
    }

    // ---------- cancel ----------
    static <T> CompletableFuture<T> cancellable(Callable<T> body, ExecutorService p) {       // 取消能传到执行线程的版本
        CompletableFuture<T> cf = new CompletableFuture<>();
        Future<?> task = p.submit(() -> { try { cf.complete(body.call()); } catch (Throwable e) { cf.completeExceptionally(e); } });
        cf.whenComplete((v, e) -> { if (e instanceof CancellationException || e instanceof TimeoutException) task.cancel(true); });
        return cf;
    }
    static void cancel() throws Exception {
        ThreadPoolExecutor io = pool("io-worker", 4, 100); String[] fate = {"?"};
        CompletableFuture<String> f = CompletableFuture.supplyAsync(() -> { try { Thread.sleep(500); fate[0] = "照常做完"; } catch (InterruptedException e) { fate[0] = "被中断"; } return "x"; }, io);
        sleep(100); boolean c = f.cancel(true); int busy = io.getActiveCount(); sleep(600);
        System.out.println("  supplyAsync 的结果调 cancel(true)：返回 " + c + "，isCancelled() = " + f.isCancelled() + "，取消后在忙的线程 " + busy + " 个，任务" + fate[0]);
        CompletableFuture<String> up = CompletableFuture.supplyAsync(() -> { sleep(300); return "上游"; }, io); CompletableFuture<String> down = up.thenApply(v -> v + "加工"); down.cancel(true);
        System.out.println("  取消下游的一步：下游 isCancelled() = " + down.isCancelled() + "，上游 isCancelled() = " + up.isCancelled() + "，上游的结果仍然是 " + up.join());
        for (String how : new String[]{"cancel(true)", "orTimeout(100 毫秒)"}) {
            fate[0] = "?"; CompletableFuture<String> g = cancellable(() -> { try { Thread.sleep(500); fate[0] = "照常做完"; } catch (InterruptedException e) { fate[0] = "被中断"; } return "x"; }, io);
            if (how.startsWith("cancel")) { sleep(100); g.cancel(true); } else g.orTimeout(100, TimeUnit.MILLISECONDS);
            sleep(200); System.out.println("  自己包一层、把取消转给线程池的 Future，" + how + "：在忙的线程 " + io.getActiveCount() + " 个，任务" + fate[0]);
        }
        System.exit(0);
    }

    // ---------- compose ----------
    static void compose() {
        ThreadPoolExecutor io = pool("io-worker", 8, 100);
        long[][] cases = {{80, 120}, {80, 1000}, {-50, 120}, {1000, 1000}};
        for (long[] c : cases) {
            Function<Long, Supplier<String>> call = d -> () -> { sleep(Math.abs(d)); if (d < 0) throw new IllegalStateException("接口返回 500"); return "查到"; };
            long t0 = System.nanoTime();
            CompletableFuture<String> place = CompletableFuture.supplyAsync(call.apply(c[0]), io).exceptionally(e -> "失败，用默认").completeOnTimeout("超时，用默认", 300, TimeUnit.MILLISECONDS);
            CompletableFuture<String> price = CompletableFuture.supplyAsync(call.apply(c[1]), io).exceptionally(e -> "失败，用默认").completeOnTimeout("超时，用默认", 300, TimeUnit.MILLISECONDS);
            String r = place.thenCombine(price, (a, b) -> "位置：" + a + "；电价：" + b).join();
            System.out.printf("  位置接口 %s，电价接口 %s：%.0f 毫秒，%s%n", desc(c[0]), desc(c[1]), ms(System.nanoTime() - t0), r);
        }
        System.exit(0);
    }
    static String desc(long d) { return d < 0 ? (-d) + " 毫秒后失败" : d + " 毫秒"; }

    // ---------- load ----------
    static void load(String mode) throws Exception {
        // 每秒 50 个请求，各查两个接口；正常各 20 毫秒；第 2～6 秒位置接口变慢到 2 秒。时限 300 毫秒，超时用默认值
        boolean cancel = !mode.equals("shared"), bulk = mode.equals("bulk");
        ThreadPoolExecutor a = pool("place-worker", bulk ? 10 : 20, bulk ? 10 : 200), b = bulk ? pool("price-worker", 10, 10) : a; int secs = 9;
        AtomicInteger[][] n = new AtomicInteger[secs][4]; for (AtomicInteger[] x : n) for (int i = 0; i < 4; i++) x[i] = new AtomicInteger(); int[] busy = new int[secs], queue = new int[secs];
        long t0 = System.nanoTime(); LongSupplier now = () -> (System.nanoTime() - t0) / 1_000_000; ScheduledThreadPoolExecutor gen = new ScheduledThreadPoolExecutor(1);
        BiFunction<ThreadPoolExecutor, Callable<String>, CompletableFuture<String>> call = (p, body) -> {
            try { return (cancel ? cancellable(body, p) : CompletableFuture.supplyAsync(() -> { try { return body.call(); } catch (Exception e) { throw new CompletionException(e); } }, p)).orTimeout(300, TimeUnit.MILLISECONDS); }
            catch (RejectedExecutionException e) { return CompletableFuture.failedFuture(e); } };
        gen.scheduleAtFixedRate(() -> { int s = (int) (now.getAsLong() / 1000); if (s >= secs) return; n[s][0].incrementAndGet();
            call.apply(a, () -> { long t = now.getAsLong(); Thread.sleep(t >= 2000 && t < 6000 ? 2000 : 20); return "位置"; }).whenComplete((v, e) -> { if (e == null) n[s][1].incrementAndGet(); });
            call.apply(b, () -> { Thread.sleep(20); return "电价"; }).whenComplete((v, e) -> { if (e == null) n[s][2].incrementAndGet(); });
        }, 0, 20, TimeUnit.MILLISECONDS);
        while (now.getAsLong() < secs * 1000L) { int s = (int) (now.getAsLong() / 1000); if (s < secs) { busy[s] = Math.max(busy[s], a.getActiveCount()); queue[s] = Math.max(queue[s], a.getQueue().size()); } sleep(10); }
        gen.shutdownNow(); sleep(500);
        System.out.println("  " + switch (mode) { case "shared" -> "两个接口共用 20 个线程，orTimeout(300 毫秒)，超时不取消底层任务"; case "cancel" -> "共用 20 个线程，超时后中断底层任务"; default -> "各用 10 个线程（队列 10），超时后中断底层任务"; });
        System.out.println("    到达的那一秒   请求  位置查到  电价查到  位置所在的池：最多在忙 队列最长");
        for (int s = 0; s < secs; s++) System.out.printf("    第 %d 秒 %14d %8d %8d %18d %8d%n", s, n[s][0].get(), n[s][1].get(), n[s][2].get(), busy[s], queue[s]);
        System.exit(0);
    }

    // ---------- cache ----------
    static final ConcurrentHashMap<String, CompletableFuture<String>> CACHE = new ConcurrentHashMap<>();
    static CompletableFuture<String> profile(String meter, Supplier<String> loader, Executor p, boolean evict) {
        CompletableFuture<String> f = CACHE.computeIfAbsent(meter, k -> CompletableFuture.supplyAsync(loader, p));
        if (evict) f.whenComplete((v, e) -> { if (e != null) CACHE.remove(meter, f); });
        return f;
    }
    static void cache() throws Exception {
        ThreadPoolExecutor io = pool("io-worker", 4, 100), req = pool("req-worker", 20, 100);
        AtomicInteger loads = new AtomicInteger(); Supplier<String> slow = () -> { loads.incrementAndGet(); sleep(300); return "档案"; };
        List<Future<String>> fs = new ArrayList<>(); long t0 = System.nanoTime(); for (int i = 0; i < 20; i++) fs.add(req.submit(() -> profile("m1", slow, io, true).join())); for (Future<String> f : fs) f.get();
        System.out.printf("  20 个线程同时要同一块表的档案，加载要 300 毫秒：加载了 %d 次，全部在 %.0f 毫秒内拿到%n", loads.get(), ms(System.nanoTime() - t0));
        for (boolean evict : new boolean[]{false, true}) {
            AtomicInteger tries = new AtomicInteger(); Supplier<String> flaky = () -> { if (tries.incrementAndGet() == 1) throw new IllegalStateException("档案库超时"); return "档案"; }; CACHE.clear(); StringBuilder sb = new StringBuilder();
            for (int i = 1; i <= 3; i++) { try { sb.append(" 第 " + i + " 次：" + profile("m2", flaky, io, evict).join()); } catch (CompletionException e) { sb.append(" 第 " + i + " 次：失败"); } sleep(20); }
            System.out.println("  第一次加载失败，" + (evict ? "失败后移除" : "失败后不移除") + "：" + sb + "（加载函数执行了 " + tries.get() + " 次）");
        }
        System.exit(0);
    }

    // ---------- tccl ----------
    static void tccl(String dir) throws Exception {
        URLClassLoader app = new URLClassLoader(new URL[]{Path.of(dir).toUri().toURL()}, CfExp.class.getClassLoader());
        Runnable find = () -> { ClassLoader c = Thread.currentThread().getContextClassLoader(); System.out.println("    " + me() + "：上下文类加载器 = " + c.getClass().getSimpleName() + "，能否找到 driver.properties：" + (c.getResource("driver.properties") != null)); };
        Thread t = new Thread(() -> { find.run(); CompletableFuture.runAsync(find).join(); }, "req-worker-1"); t.setContextClassLoader(app); t.start(); t.join();
    }

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "where" -> where(); case "dflt" -> dflt(); case "starve" -> starve(); case "fork" -> fork(a[1]); case "steal" -> steal(); case "blocker" -> blocker(a[1]);
            case "error" -> error(); case "timeout" -> timeout(); case "cancel" -> cancel(); case "compose" -> compose(); case "load" -> load(a[1]); case "cache" -> cache(); case "tccl" -> tccl(a[1]);
            default -> System.out.println("未知模式");
        }
    }
}
