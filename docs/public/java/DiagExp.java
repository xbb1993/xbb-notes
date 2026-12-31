import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.Pattern;

/**
 * 专题 16 的故障程序：每个模式是一种故障，启动后打印 READY pid=…，供 top、jstack、jfr 观察（JDK 17）。所有名称和数据都是虚构的。
 *   regex      一条格式不对的数据让正则表达式陷入回溯，占满一个核
 *   backtrack  几个正则表达式在匹配失败时要多久
 *   gc         堆几乎满了，CPU 花在垃圾回收上（用 -Xmx128m 运行）
 *   switching  很多线程互相叫醒，CPU 花在线程切换上
 *   dbslow     数据库变慢，工作线程都在等它回应
 *   dbleak     出错的分支忘了还数据库连接，连接池被掏空
 *   clinit     两个类的静态初始化互相等
 *   hot 秒数 [append]  一段正常的批处理，用来画火焰图；append：把 String.format 换成直接拼接
 *   park N     N 个空闲线程，用来量抓一次转储要停多久
 */
public class DiagExp {
    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { throw new RuntimeException(e); } }
    static ExecutorService pool(String name, int n) { AtomicInteger s = new AtomicInteger(); return new ThreadPoolExecutor(n, n, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> new Thread(r, name + "-" + s.incrementAndGet())); }
    static void ready() { System.out.println("READY pid=" + ProcessHandle.current().pid()); System.out.flush(); }

    // ---------- regex ----------
    static class MeterTag {
        static final Pattern TAG = Pattern.compile("([A-Za-z0-9]+[-_]?){1,64}@v[0-9]+");      // 例如 north-line2-m001@v1
        static boolean valid(String tag) { return TAG.matcher(tag).matches(); }
    }
    static void regex() {
        ExecutorService p = pool("parse-worker", 4); AtomicInteger ok = new AtomicInteger();
        for (int i = 0; i < 2000; i++) { int n = i; p.execute(() -> { sleep(5); if (MeterTag.valid("north-line2-m" + n + "@v1")) ok.incrementAndGet(); }); }
        sleep(500); p.execute(() -> MeterTag.valid("northline2building7floor3meter0001"));       // 少了 @v1
        sleep(4000); ready(); sleep(600_000);
    }

    static void backtrack() throws Exception {
        String[][] c = {{"(\\w+\\s?)*:", "a"}, {"(x+x+)+y", "x"}, {"(a|aa)+b", "a"}, {"([A-Za-z0-9]+[-_]?){1,64}@v[0-9]+", "a"}, {"[A-Za-z0-9]+([-_][A-Za-z0-9]+){0,63}@v[0-9]+", "a"}};
        for (String[] e : c) { Pattern pt = Pattern.compile(e[0]); StringBuilder sb = new StringBuilder();
            for (int n : new int[]{16, 20, 24, 28, 32}) { String in = e[1].repeat(n); double[] d = {-1}; Thread t = new Thread(() -> { long q = System.nanoTime(); pt.matcher(in).matches(); d[0] = (System.nanoTime() - q) / 1e6; }); t.setDaemon(true); t.start(); t.join(3000);
                sb.append(String.format("  %d 个字符：%s", n, d[0] < 0 ? "超过 3 秒" : String.format("%.1f 毫秒", d[0]))); if (d[0] < 0) break; }
            System.out.println("  " + e[0] + sb); }
        System.exit(0);
    }

    // ---------- gc ----------
    static final List<byte[]> CACHE = new ArrayList<>();
    static volatile Object sink;
    static void gc() {
        long max = Runtime.getRuntime().maxMemory(); while (true) { Runtime r = Runtime.getRuntime(); if (r.totalMemory() - r.freeMemory() > max * 0.80) { System.gc(); if (r.totalMemory() - r.freeMemory() > max * 0.80) break; } CACHE.add(new byte[1024]); }
        ExecutorService p = pool("parse-worker", 2); for (int i = 0; i < 2; i++) p.execute(() -> { while (true) { List<String> batch = new ArrayList<>(); for (int k = 0; k < 2000; k++) batch.add("m" + k + ",12.5"); sink = batch; } });
        sleep(3000); ready(); sleep(600_000);
    }

    // ---------- switching ----------
    static void switching() {
        for (int i = 0; i < 4; i++) { SynchronousQueue<Integer> a = new SynchronousQueue<>(), b = new SynchronousQueue<>();
            new Thread(() -> { try { while (true) { a.put(1); b.take(); } } catch (InterruptedException e) { } }, "ping-" + i).start();
            new Thread(() -> { try { while (true) { a.take(); b.put(1); } } catch (InterruptedException e) { } }, "pong-" + i).start(); }
        sleep(1000); ready(); sleep(600_000);
    }

    // ---------- 数据库连接池：8 个连接，对面是本机的一个假数据库 ----------
    static volatile int dbDelay = 20;
    static ServerSocket db;
    static class Conn { final Socket s; Conn() throws IOException { s = new Socket("127.0.0.1", db.getLocalPort()); }
        String query(String sql) throws IOException { s.getOutputStream().write((sql + "\n").getBytes(StandardCharsets.UTF_8)); int c; StringBuilder sb = new StringBuilder(); while ((c = s.getInputStream().read()) != '\n') { if (c < 0) throw new EOFException(); sb.append((char) c); } return sb.toString(); } }
    static class ConnPool { final BlockingQueue<Conn> idle = new ArrayBlockingQueue<>(8); ConnPool() throws IOException { for (int i = 0; i < 8; i++) idle.add(new Conn()); }
        Conn borrow() throws InterruptedException { return idle.take(); } void giveBack(Conn c) { idle.add(c); } }
    static ConnPool conns;
    static class ReadingDao {
        static void save(String row) throws Exception { Conn c = conns.borrow(); try { c.query("insert " + row); } finally { conns.giveBack(c); } }
        static void saveLeaky(String row) throws Exception { Conn c = conns.borrow(); c.query("insert " + row); if (row.endsWith("bad")) throw new IllegalStateException("数据不对"); conns.giveBack(c); }   // 出错时没有还
    }
    static void startDb() throws IOException {
        db = new ServerSocket(0); Thread t = new Thread(() -> { while (true) { try { Socket s = db.accept(); Thread h = new Thread(() -> { try { BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream())); while (r.readLine() != null) { Thread.sleep(dbDelay); s.getOutputStream().write("ok\n".getBytes()); } } catch (Exception e) { } }, "fake-db"); h.setDaemon(true); h.start(); } catch (IOException e) { return; } } }, "fake-db-accept"); t.setDaemon(true); t.start();
        conns = new ConnPool();
    }
    static void dbCase(boolean leak) throws Exception {
        startDb(); ThreadPoolExecutor p = (ThreadPoolExecutor) pool("ingest-worker", 16); AtomicInteger done = new AtomicInteger(), n = new AtomicInteger();
        ScheduledThreadPoolExecutor gen = new ScheduledThreadPoolExecutor(1, r -> new Thread(r, "kafka-poll"));
        gen.scheduleAtFixedRate(() -> { int id = n.incrementAndGet(); String row = "m" + id + (leak && id % 25 == 0 ? " bad" : ""); p.execute(() -> { try { if (leak) ReadingDao.saveLeaky(row); else ReadingDao.save(row); done.incrementAndGet(); } catch (IllegalStateException e) { } catch (Exception e) { throw new RuntimeException(e); } }); }, 0, 10, TimeUnit.MILLISECONDS);
        for (int i = 1; i <= 5; i++) { int before = done.get(); sleep(1000); System.out.printf("  第 %d 秒：入库 %d 批，在忙的线程 %d 个，队列里 %d 批%n", i, done.get() - before, p.getActiveCount(), p.getQueue().size()); if (i == 2 && !leak) { dbDelay = 5000; System.out.println("  （数据库从这时起每次要 5 秒）"); } }
        ready(); sleep(600_000);
    }

    // ---------- clinit ----------
    static class MeterRegistry { static final int SIZE; static { sleep(200); SIZE = SiteRegistry.COUNT_BASE() + 1; } static int size() { return SIZE; } }
    static class SiteRegistry { static final int COUNT; static { sleep(200); COUNT = MeterRegistry.size() + 1; } static int COUNT_BASE() { return COUNT; } }
    static void clinit() {
        new Thread(() -> MeterRegistry.size(), "recv-worker-1").start(); new Thread(() -> SiteRegistry.COUNT_BASE(), "recv-worker-2").start(); sleep(600);
        new Thread(() -> MeterRegistry.size(), "recv-worker-3").start(); sleep(300); ready(); sleep(600_000);
    }

    // ---------- hot：解析 → 校验 → 算增量 → 拼 SQL ----------
    static final Map<String, Double> LAST = new ConcurrentHashMap<>();
    static final DateTimeFormatter F = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    static String[] parse(String line) { return line.split(","); }
    static long parseTime(String s) { return LocalDateTime.parse(s, F).toEpochSecond(ZoneOffset.UTC); }
    static double delta(String meter, double v) { Double old = LAST.put(meter, v); return old == null ? 0 : v - old; }
    static boolean append;
    static String toSql(String meter, long ts, double d) { return append ? toSqlAppend(meter, ts, d) : String.format("('%s',%d,%.3f)", meter, ts, d); }
    static String toSqlAppend(String meter, long ts, double d) {            // 同样的输出，保留三位小数
        long v = Math.round(Math.abs(d) * 1000); String frac = Long.toString(v % 1000);
        return new StringBuilder(48).append("('").append(meter).append("',").append(ts).append(',').append(d < 0 && v > 0 ? "-" : "").append(v / 1000).append('.').append("000", 0, 3 - frac.length()).append(frac).append(')').toString();
    }
    static int handleBatch(List<String> batch) { StringBuilder sql = new StringBuilder("insert into reading values "); for (String line : batch) { String[] c = parse(line); sql.append(toSql(c[0], parseTime(c[1]), delta(c[0], Double.parseDouble(c[2])))).append(','); } return sql.length(); }
    static void hot(int secs) {
        List<String> batch = new ArrayList<>(); for (int i = 0; i < 500; i++) batch.add("m" + i + ",2026-01-01 08:" + String.format("%02d:%02d", i / 60, i % 60) + "," + (100 + i * 0.25));
        ready(); long n = 0, end = System.nanoTime() + secs * 1_000_000_000L; ExecutorService p = pool("ingest-worker", 1); Future<Long> f = p.submit(() -> { long k = 0; while (System.nanoTime() < end) { sink = handleBatch(batch); k += 500; } return k; });
        try { n = f.get(); } catch (Exception e) { e.printStackTrace(); } System.out.printf("  每秒处理 %.0f 条%n", n / (double) secs); System.exit(0);
    }

    static void park(int n) { for (int i = 0; i < n; i++) { Thread t = new Thread(() -> sleep(600_000), "idle-" + i); t.setDaemon(true); t.start(); } sleep(500); ready(); sleep(600_000); }

    public static void main(String[] a) throws Exception {
        switch (a[0]) { case "regex" -> regex(); case "backtrack" -> backtrack(); case "gc" -> gc(); case "switching" -> switching(); case "dbslow" -> dbCase(false); case "dbleak" -> dbCase(true); case "clinit" -> clinit(); case "hot" -> { append = a.length > 2; hot(Integer.parseInt(a[1])); } case "park" -> park(Integer.parseInt(a[1])); default -> System.out.println("未知模式"); }
    }
}
