import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * 专题 5：几种把堆占满的方式（全部是虚构的入库服务）。
 * 用法：java -Xmx512m LeakExp <cache|threadlocal|listener|bigquery|healthy>
 *   cache        想缓存“每块表最近一条读数”，键里却带上了时间戳，每条读数都成了新键
 *   threadlocal  线程池里的任务把读数攒在线程本地的缓冲里，处理完忘了清
 *   listener     每个连接注册一个监听器，连接关闭时忘了注销
 *   bigquery     没有泄漏；运行 20 秒后来了一个一次查出 300 万行的报表请求（-Drows 可调）
 *   healthy      没有泄漏，作对照
 * -Drate 每秒处理多少条读数（默认 25000）
 */
public class LeakExp {
    record Reading(String meter, long ts, double kwh) {}

    static final int RATE = Integer.getInteger("rate", 25_000);
    static long seq;
    static volatile double sink;

    static Reading next() {
        long s = seq++;
        return new Reading("m" + (1_000_000 + s % 10_000), s, s % 977 / 10.0);
    }

    // ---- cache ----
    static final Map<String, Reading> latest = new HashMap<>();

    static void cache(Reading r) {
        String key = r.meter() + "@" + r.ts();      // 本意是按电表编号缓存，多拼了一个时间戳
        latest.put(key, r);
    }

    // ---- threadlocal ----
    static final ThreadLocal<List<Reading>> buffer = ThreadLocal.withInitial(ArrayList::new);
    static final ExecutorService pool = Executors.newFixedThreadPool(4, r -> { Thread t = new Thread(r); t.setDaemon(true); return t; });

    static void threadLocal(List<Reading> batch) {
        pool.execute(() -> {
            List<Reading> buf = buffer.get();
            buf.addAll(batch);
            double sum = 0;
            for (Reading r : buf) sum += r.kwh();
            sink = sum;                             // 处理完应该 buf.clear() 或 buffer.remove()，这里漏了
        });
    }

    // ---- listener ----
    static final List<Consumer<Reading>> listeners = new CopyOnWriteArrayList<>();

    static final class Session {
        final byte[] recvBuffer = new byte[16 * 1024];
        double total;
        Session() { listeners.add(this::onReading); }   // 连接关闭时没有对应的 remove
        void onReading(Reading r) { total += r.kwh(); }
    }

    // ---- bigquery ----
    static List<Reading> report(int rows) {
        List<Reading> all = new ArrayList<>();
        for (int i = 0; i < rows; i++) all.add(next());
        return all;
    }

    public static void main(String[] a) throws Exception {
        String mode = a[0];
        int rows = Integer.getInteger("rows", 3_000_000);
        long start = System.currentTimeMillis(), lastPrint = start;
        int perTick = RATE / 10;
        boolean reported = false;
        for (long tick = 0; ; tick++) {
            List<Reading> batch = new ArrayList<>(perTick);
            for (int i = 0; i < perTick; i++) batch.add(next());
            switch (mode) {
                case "cache" -> { for (Reading r : batch) cache(r); }
                case "threadlocal" -> threadLocal(batch);
                case "listener" -> { for (int i = 0; i < perTick / 100; i++) new Session(); if (!listeners.isEmpty()) listeners.get(0).accept(batch.get(0)); }
                case "bigquery" -> {
                    if (!reported && System.currentTimeMillis() - start > 20_000) {
                        reported = true;
                        System.out.println("报表请求到来，查 " + rows + " 行");
                        System.out.println("报表请求结束，共 " + report(rows).size() + " 行");   // 结果用完就不再被引用
                    }
                }
                default -> { }
            }
            double sum = 0;
            for (Reading r : batch) sum += r.kwh();
            sink = sum;
            long now = System.currentTimeMillis();
            if (now - lastPrint >= 10_000) {
                lastPrint = now;
                long used = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() >> 20;
                System.out.printf("运行 %d 秒，已处理 %d 万条，堆已用 %d MB%n", (now - start) / 1000, seq / 10_000, used);
            }
            long sleep = start + (tick + 1) * 100 - System.currentTimeMillis();
            if (sleep > 0) Thread.sleep(sleep);
        }
    }
}
