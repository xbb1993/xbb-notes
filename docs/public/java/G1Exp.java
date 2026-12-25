// 专题 3 实验：G1 的回收循环、大对象、退化成 Full GC（数据全部虚构）
// 用法：java -Xlog:gc*:file=gc.log -cp out G1Exp <cycle|hum|humsize> ，参数用 -D 传入
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

public class G1Exp {
    static final class Reading {
        final String meter; final long ts; final double kwh;
        Reading(String meter, long ts, double kwh) { this.meter = meter; this.ts = ts; this.kwh = kwh; }
    }
    static Object sink;

    // cycle：一个“最近读数”缓存（entries 条，长期存活，但内容不断被新读数替换）+ 每批的临时对象
    static void cycle() {
        int entries = Integer.getInteger("entries", 3_000_000), batch = Integer.getInteger("batch", 5_000);
        int replace = Integer.getInteger("replace", 100), seconds = Integer.getInteger("seconds", 30);
        Reading[][] cache = new Reading[entries / 1000][1000];        // 分成小数组，避免缓存本身变成大对象
        long seq = 0;
        for (int i = 0; i < entries; i++, seq++) cache[i / 1000][i % 1000] = new Reading("m" + (1_000_000 + i), seq, seq * 0.25);
        System.out.printf("缓存 %d 条已装好，开始处理%n", entries);
        SplittableRandom rnd = new SplittableRandom(42);
        long batches = 0, end = System.nanoTime() + seconds * 1_000_000_000L;
        double sum = 0;
        while (System.nanoTime() < end) {
            Reading[] b = new Reading[batch];
            for (int i = 0; i < batch; i++, seq++) b[i] = new Reading("m" + (1_000_000 + (seq % entries)), seq, seq * 0.25);
            for (int i = 0; i < batch; i++) sum += b[i].kwh;
            for (int i = 0; i < replace; i++) { int k = rnd.nextInt(entries); cache[k / 1000][k % 1000] = b[i]; }   // 这几条活下来，替换掉缓存里的旧读数
            batches++;
        }
        System.out.printf("%d 秒处理 %d 批（每秒 %.0f 万条）%s%n", seconds, batches, batches * (double) batch / seconds / 1e4, sum > 0 ? "" : "?");
    }

    // hum：不停地申请 size 字节的缓冲区（模拟把一批读数序列化成一个 byte[]），同时保留最近 keep 个
    static void hum() {
        int size = Integer.getInteger("size", 600 * 1024), keep = Integer.getInteger("keep", 20), seconds = Integer.getInteger("seconds", 15);
        boolean refs = Boolean.getBoolean("refs");                    // true：改用同样大小的引用数组（Object[]）
        Object[] ring = new Object[keep];
        long n = 0, end = System.nanoTime() + seconds * 1_000_000_000L;
        List<Reading> small = new ArrayList<>();
        while (System.nanoTime() < end) {
            Object buf = refs ? new Object[size / 4] : new byte[size];
            ring[(int) (n % keep)] = buf;
            for (int i = 0; i < 200; i++) small.add(new Reading("m" + i, n, i));   // 伴随一些普通小对象
            if (small.size() > 20_000) small = new ArrayList<>();
            n++;
            if ((n & 255) == 0) try { Thread.sleep(1); } catch (InterruptedException e) { }
        }
        System.out.printf("%d 秒申请了 %d 个 %d KB 的%s%n", seconds, n, size / 1024, refs ? "引用数组" : "缓冲区");
    }

    // humsize：一次申请 100 个 size 字节的 byte[]（含对象头）并保留，随后触发一次 GC，看日志里 Humongous regions 的个数
    static void humsize() {
        int total = Integer.getInteger("total", 524288);              // 对象总字节数（含 16 字节数组头）
        byte[][] hold = new byte[100][];
        for (int i = 0; i < 100; i++) hold[i] = new byte[total - 16];
        sink = hold;
        System.gc();
        System.out.printf("申请了 100 个总大小为 %d 字节的 byte[]%n", total);
    }

    public static void main(String[] args) {
        switch (args[0]) {
            case "cycle": cycle(); break;
            case "hum": hum(); break;
            case "humsize": humsize(); break;
            default: throw new IllegalArgumentException(args[0]);
        }
    }
}
