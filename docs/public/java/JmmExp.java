import java.io.OutputStream;
import java.io.PrintStream;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 专题 7 实验：一个线程写、另一个线程读，中间会发生什么（所有名称和数据均为虚构）。
 *
 *   java JmmExp stop <plain|volatile|print|sync|sleep>   一个靠标志位停下的线程，停得下来吗
 *   java JmmExp dekker <plain|volatile>                  两个线程各写一个变量再读对方的，会不会都读到旧值
 *   java JmmExp count <plain|volatile|sync|atomic>       两个线程各加 2000 万次，结果是多少
 *   java JmmExp cost                                     普通字段与 volatile 字段的读写各要多久
 *   java JmmExp publish <plain|final|escape|escape-final>  不加同步地把新对象交给另一个线程，会不会看到没构造完的
 *
 * 可调：-Dseconds=运行秒数（publish）  -Dn=次数（count、cost）
 */
public class JmmExp {

    // ---------------------------------------------------------------- stop
    static boolean stopPlain;                 // 普通字段
    static volatile boolean stopVolatile;     // volatile 字段
    static final PrintStream NOWHERE = new PrintStream(OutputStream.nullOutputStream());
    static volatile long progress;            // 工作线程每隔一阵报一次进度，证明它还在转

    static long spinPlain()    { long n = 0; while (!stopPlain) { n++; } return n; }
    static long spinVolatile() { long n = 0; while (!stopVolatile) { n++; } return n; }
    static long spinPrint()    { long n = 0; while (!stopPlain) { n++; NOWHERE.println(n); } return n; }   // 循环里多一句"打印"
    static long spinSync()     { long n = 0; while (!stopPlain) { n++; synchronized (JmmExp.class) { } } return n; }   // 多一个空的同步块
    static long spinSleep() throws InterruptedException { long n = 0; while (!stopPlain) { n++; Thread.sleep(1); } return n; }

    static void stop(String kind) throws Exception {
        long[] result = {-1};
        Thread worker = new Thread(() -> {
            try {
                result[0] = switch (kind) {
                    case "plain" -> spinPlain();
                    case "volatile" -> spinVolatile();
                    case "print" -> spinPrint();
                    case "sync" -> spinSync();
                    case "sleep" -> spinSleep();
                    default -> throw new IllegalArgumentException(kind);
                };
            } catch (InterruptedException e) { throw new RuntimeException(e); }
        }, "worker");
        worker.setDaemon(true);               // 停不下来时不至于拖住进程
        worker.start();
        Thread.sleep(1000);                   // 让循环先跑 1 秒，足够被编译
        stopPlain = true; stopVolatile = true;
        long t0 = System.nanoTime();
        worker.join(3000);                    // 最多再等 3 秒
        if (worker.isAlive())
            System.out.printf("%-8s 主线程把标志设成 true 之后 3 秒，工作线程还在转（状态 %s）%n", kind, worker.getState());
        else
            System.out.printf("%-8s 工作线程在 %.1f 毫秒后停下，共转了 %,d 圈%n", kind, (System.nanoTime() - t0) / 1e6, result[0]);
    }

    // ---------------------------------------------------------------- dekker
    static final class Plain { int x, y, r1, r2; }
    static final class Vol   { volatile int x, y; int r1, r2; }
    static volatile int progressA, progressB;     // 两个线程每做完一小段就对一下进度，保证它们始终在处理同一段
    static final int STRIDE = 16;

    static void dekker(String kind) throws Exception {
        int n = Integer.getInteger("n", 4_000_000);
        boolean vol = kind.equals("volatile");
        Plain[] ps = vol ? null : new Plain[n];
        Vol[] vs = vol ? new Vol[n] : null;
        for (int i = 0; i < n; i++) { if (vol) vs[i] = new Vol(); else ps[i] = new Plain(); }
        // 线程甲：x = 1; r1 = y      线程乙：y = 1; r2 = x
        Thread a = new Thread(() -> {
            for (int s = 0; s < n / STRIDE; s++) {
                for (int i = s * STRIDE; i < (s + 1) * STRIDE; i++) {
                    if (vol) { Vol v = vs[i]; v.x = 1; v.r1 = v.y; } else { Plain p = ps[i]; p.x = 1; p.r1 = p.y; }
                }
                progressA = s + 1; while (progressB < s + 1) Thread.onSpinWait();
            }
        });
        Thread b = new Thread(() -> {
            for (int s = 0; s < n / STRIDE; s++) {
                for (int i = s * STRIDE; i < (s + 1) * STRIDE; i++) {
                    if (vol) { Vol v = vs[i]; v.y = 1; v.r2 = v.x; } else { Plain p = ps[i]; p.y = 1; p.r2 = p.x; }
                }
                progressB = s + 1; while (progressA < s + 1) Thread.onSpinWait();
            }
        });
        long t0 = System.nanoTime();
        a.start(); b.start(); a.join(); b.join();
        long[] c = new long[4];
        for (int i = 0; i < n; i++) { int r1 = vol ? vs[i].r1 : ps[i].r1, r2 = vol ? vs[i].r2 : ps[i].r2; c[r1 * 2 + r2]++; }
        System.out.printf("%-8s %,d 组，用时 %.1f 秒：(r1,r2) = (0,1) %,d 次，(1,0) %,d 次，(1,1) %,d 次，(0,0) %,d 次%n",
                kind, n, (System.nanoTime() - t0) / 1e9, c[1], c[2], c[3], c[0]);
    }

    // ---------------------------------------------------------------- count
    static long plainCount; static volatile long volCount; static long syncCount; static final AtomicLong atomicCount = new AtomicLong();
    static final Object LOCK = new Object();

    static void count(String kind) throws Exception {
        int n = Integer.getInteger("n", 20_000_000);
        Runnable r = switch (kind) {
            case "plain" -> () -> { for (int i = 0; i < n; i++) plainCount++; };
            case "volatile" -> () -> { for (int i = 0; i < n; i++) volCount++; };
            case "sync" -> () -> { for (int i = 0; i < n; i++) synchronized (LOCK) { syncCount++; } };
            case "atomic" -> () -> { for (int i = 0; i < n; i++) atomicCount.incrementAndGet(); };
            default -> throw new IllegalArgumentException(kind);
        };
        Thread a = new Thread(r), b = new Thread(r);
        long t0 = System.nanoTime();
        a.start(); b.start(); a.join(); b.join();
        long v = switch (kind) { case "plain" -> plainCount; case "volatile" -> volCount; case "sync" -> syncCount; default -> atomicCount.get(); };
        System.out.printf("%-8s 两个线程各加 %,d 次，应得 %,d，实得 %,d（少了 %,d），用时 %.2f 秒%n", kind, n, 2L * n, v, 2L * n - v, (System.nanoTime() - t0) / 1e9);
    }

    // ---------------------------------------------------------------- cost
    static long plainField; static volatile long volField; static volatile long sink;

    static void cost() {
        int n = Integer.getInteger("n", 200_000_000);
        int[] data = new int[1024]; for (int i = 0; i < data.length; i++) data[i] = i * 31;
        for (int round = 1; round <= 3; round++) {
            // 每一圈：写一次字段，再读一个别的数据。写完紧接着有读，是程序里最常见的情形
            long acc = 0, t = System.nanoTime();
            for (int i = 0; i < n; i++) { plainField = i; acc += data[i & 1023]; }
            double pw = (System.nanoTime() - t) / (double) n; sink = acc;
            acc = 0; t = System.nanoTime();
            for (int i = 0; i < n; i++) { volField = i; acc += data[i & 1023]; }
            double vw = (System.nanoTime() - t) / (double) n; sink = acc;
            // 每一圈：读一次字段
            acc = 0; t = System.nanoTime();
            for (int i = 0; i < n; i++) acc += plainField ^ i;
            double pr = (System.nanoTime() - t) / (double) n; sink = acc;
            acc = 0; t = System.nanoTime();
            for (int i = 0; i < n; i++) acc += volField ^ i;
            double vr = (System.nanoTime() - t) / (double) n; sink = acc;
            System.out.printf("第 %d 轮（纳秒/圈）：写普通字段 %.2f，写 volatile 字段 %.2f；读普通字段 %.2f，读 volatile 字段 %.2f%n", round, pw, vw, pr, vr);
        }
    }

    // ---------------------------------------------------------------- publish
    static final class Tariff  { int a, b, c, d; Tariff(int v) { a = v; b = v; c = v; d = v; } }              // 普通字段
    static final class TariffF { final int a, b, c, d; TariffF(int v) { a = v; b = v; c = v; d = v; } }     // final 字段
    // 下面两个类在构造函数的第一行就把 this 交了出去：引用先于字段的赋值被别的线程拿到
    static final class TariffE  { int a, b, c, d; TariffE(int v) { sharedE = this; a = v; b = v; c = v; d = v; } }
    static final class TariffEF { final int a, b, c, d; TariffEF(int v) { sharedEF = this; a = v; b = v; c = v; d = v; } }
    static Tariff shared; static TariffF sharedF; static TariffE sharedE; static TariffEF sharedEF;   // 都不是 volatile：发布时没有任何同步
    static volatile boolean done; static volatile int readerTick;

    static void publish(String kind) throws Exception {
        int seconds = Integer.getInteger("seconds", 10);
        long[] seen = new long[6];              // 读到的四个字段之和：0～4；下标 5 记读到 null 的次数
        long[] published = {0};
        Thread writer = new Thread(() -> {
            long k = 0;
            while (!done) {
                switch (kind) {
                    case "plain" -> shared = new Tariff(1);
                    case "final" -> sharedF = new TariffF(1);
                    case "escape" -> new TariffE(1);
                    case "escape-final" -> new TariffEF(1);
                    default -> throw new IllegalArgumentException(kind);
                }
                k++;
            }
            published[0] = k;
        });
        Thread reader = new Thread(() -> {
            while (!done) {
                int tick = readerTick;          // 读一个只有自己用的 volatile 变量：只为让编译器每圈都重新读共享的引用
                int s;
                switch (kind) {
                    case "plain" -> { Tariff t = shared; if (t == null) { seen[5]++; continue; } s = t.a + t.b + t.c + t.d; }
                    case "final" -> { TariffF t = sharedF; if (t == null) { seen[5]++; continue; } s = t.a + t.b + t.c + t.d; }
                    case "escape" -> { TariffE t = sharedE; if (t == null) { seen[5]++; continue; } s = t.a + t.b + t.c + t.d; }
                    default -> { TariffEF t = sharedEF; if (t == null) { seen[5]++; continue; } s = t.a + t.b + t.c + t.d; }
                }
                seen[s + tick]++;
            }
        });
        writer.start(); reader.start();
        Thread.sleep(seconds * 1000L); done = true; writer.join(); reader.join();
        System.out.printf("%-12s %d 秒内发布了 %,d 个对象；读线程看到四个字段之和为 4 的 %,d 次，为 3 的 %,d 次，为 2 的 %,d 次，为 1 的 %,d 次，为 0 的 %,d 次%n",
                kind, seconds, published[0], seen[4], seen[3], seen[2], seen[1], seen[0]);
    }

    public static void main(String[] args) throws Exception {
        String kind = args.length > 1 ? args[1] : "plain";
        switch (args[0]) {
            case "stop" -> stop(kind);
            case "dekker" -> dekker(kind);
            case "count" -> count(kind);
            case "cost" -> cost();
            case "publish" -> publish(kind);
            default -> System.out.println("用法见文件头部注释");
        }
    }
}
