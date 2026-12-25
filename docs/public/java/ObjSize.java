// 专题 1 实验：一条读数在堆里占多少字节（数据全部虚构）
// 用法：java -cp out ObjSize <A|B|C|D|E> [条数]，启动后用 jcmd <pid> GC.class_histogram 看各个类的实例数与字节数
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ObjSize {
    static final class Reading {            // A、B、E：电表编号用字符串
        String meter; long ts; double kwh;
        Reading(String meter, long ts, double kwh) { this.meter = meter; this.ts = ts; this.kwh = kwh; }
    }
    static final class ReadingById {        // C：电表编号换成 int
        int meterId; long ts; double kwh;
        ReadingById(int meterId, long ts, double kwh) { this.meterId = meterId; this.ts = ts; this.kwh = kwh; }
    }
    static Object keep;

    static void offsets(Class<?> c, String... fields) throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true);
        sun.misc.Unsafe u = (sun.misc.Unsafe) f.get(null);
        StringBuilder sb = new StringBuilder(c.getSimpleName() + " 字段偏移：");
        for (String n : fields) sb.append(n).append("@").append(u.objectFieldOffset(c.getDeclaredField(n))).append("  ");
        System.out.println(sb);
        if (c == Reading.class)
            System.out.println("数组的第一个元素偏移：byte[]@" + u.arrayBaseOffset(byte[].class) + "  long[]@" + u.arrayBaseOffset(long[].class)
                + "  Object[]@" + u.arrayBaseOffset(Object[].class) + "，每个引用占 " + u.arrayIndexScale(Object[].class) + " 字节");
    }
    static long used() { System.gc(); Runtime r = Runtime.getRuntime(); return r.totalMemory() - r.freeMemory(); }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "A";
        int n = args.length > 1 ? Integer.parseInt(args[1]) : 1_000_000;
        offsets(Reading.class, "meter", "ts", "kwh");
        offsets(ReadingById.class, "meterId", "ts", "kwh");
        offsets(String.class, "value", "hash", "coder", "hashIsZero");
        long before = used();
        long t0 = 1_800_000_000_000L;
        switch (mode) {
            case "A": {     // 每条读数自带一个新字符串（从 JSON 解析出来时就是这样）
                Reading[] a = new Reading[n];
                for (int i = 0; i < n; i++) a[i] = new Reading("m" + (1_000_000 + i), t0 + i, 1000.5 + i);
                keep = a; break; }
            case "B": {     // 1000 块表各 n/1000 条，同一块表的读数共用同一个字符串对象
                String[] meters = new String[1000];
                for (int m = 0; m < 1000; m++) meters[m] = "m" + (1_000_000 + m);
                Reading[] a = new Reading[n];
                for (int i = 0; i < n; i++) a[i] = new Reading(meters[i % 1000], t0 + i, 1000.5 + i);
                keep = new Object[]{meters, a}; break; }
            case "C": {     // 电表编号用 int
                ReadingById[] a = new ReadingById[n];
                for (int i = 0; i < n; i++) a[i] = new ReadingById(1_000_000 + i, t0 + i, 1000.5 + i);
                keep = a; break; }
            case "D": {     // 不建对象，三列各放一个基本类型数组
                int[] meter = new int[n]; long[] ts = new long[n]; double[] kwh = new double[n];
                for (int i = 0; i < n; i++) { meter[i] = 1_000_000 + i; ts[i] = t0 + i; kwh[i] = 1000.5 + i; }
                keep = new Object[]{meter, ts, kwh}; break; }
            case "E": {     // “最近读数”缓存：HashMap<电表编号, 读数>
                Map<String, Reading> m = new HashMap<>();
                for (int i = 0; i < n; i++) { String k = "m" + (1_000_000 + i); m.put(k, new Reading(k, t0 + i, 1000.5 + i)); }
                keep = m; break; }
            default: throw new IllegalArgumentException(mode);
        }
        long after = used();
        System.out.printf("方式 %s：%d 条读数，堆占用增加 %.1f MB，平均每条 %.1f 字节%n", mode, n, (after - before) / 1048576.0, (after - before) / (double) n);
        System.out.println("READY pid=" + ProcessHandle.current().pid());
        Thread.sleep(Long.getLong("holdMs", 0));
    }
}
