import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.Deflater;

/**
 * 专题 5：堆外内存上涨的几种情况。
 * 用法：java -Xmx256m -XX:NativeMemoryTracking=summary OffHeapExp <模式>
 *   direct-leak   每秒留住 5 个 1 MB 的直接内存缓冲区（泄漏）
 *   direct-lazy   申请 300 MB 直接内存，等持有它的小对象进了老年代再放手：看这 300 MB 什么时候真正释放
 *   direct-churn  反复申请并马上丢弃 1 MB 的直接内存缓冲区，配合 -XX:MaxDirectMemorySize 与 -XX:+DisableExplicitGC 看差别
 *   threads       每秒新建 20 个线程池（各 1 个线程），用完不关
 *   zip           每秒新建 100 个 Deflater，用完不调用 end()，并且一直留着引用
 *   zip-free      建 2000 个 Deflater 后全部 end()，看进程内存还不还给系统
 */
public class OffHeapExp {
    static final List<Object> keep = new ArrayList<>();
    static volatile Object sink;
    static volatile Object held;

    static long rssMb() throws Exception {
        for (String l : Files.readAllLines(Path.of("/proc/self/status")))
            if (l.startsWith("VmRSS")) return Long.parseLong(l.replaceAll("\\D", "")) / 1024;
        return -1;
    }

    static String direct() {
        for (BufferPoolMXBean b : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class))
            if (b.getName().equals("direct")) return b.getCount() + " 个、" + (b.getMemoryUsed() >> 20) + " MB";
        return "?";
    }

    static void report(long t0, String extra) throws Exception {
        long heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() >> 20;
        System.out.printf("第 %3d 秒：RSS %4d MB，堆已用 %3d MB，直接内存 %s，线程 %d 个%s%n",
                (System.currentTimeMillis() - t0) / 1000, rssMb(), heap, direct(), Thread.activeCount(), extra);
    }

    /** 制造一些短命对象，让年轻代照常回收 */
    static void youngGarbage(int mb) {
        for (int i = 0; i < mb * 16; i++) sink = new byte[64 * 1024];
    }

    public static void main(String[] a) throws Exception {
        String mode = a[0];
        int seconds = Integer.getInteger("seconds", 60);
        long t0 = System.currentTimeMillis();
        System.out.println("pid " + ProcessHandle.current().pid());
        switch (mode) {
            case "direct-leak" -> {
                for (int s = 0; s < seconds; s++) {
                    for (int i = 0; i < 5; i++) { ByteBuffer b = ByteBuffer.allocateDirect(1 << 20); b.put(0, (byte) 1); keep.add(b); }
                    youngGarbage(20);
                    if (s % 10 == 9) report(t0, "");
                    Thread.sleep(1000);
                }
            }
            case "direct-lazy" -> {
                report(t0, "  ← 开始");
                List<ByteBuffer> tmp = new ArrayList<>();
                for (int i = 0; i < 300; i++) { ByteBuffer b = ByteBuffer.allocateDirect(1 << 20); for (int p = 0; p < (1 << 20); p += 4096) b.put(p, (byte) 1); tmp.add(b); }
                held = tmp;                                              // 放进静态字段，保证这段时间它确实被引用着
                report(t0, "  ← 申请了 300 MB");
                System.gc();                                             // 一次全堆回收把幸存对象都压进老年代：模拟“这些缓冲区已经用了很久”
                report(t0, "  ← 持有它们的对象已在老年代");
                held = null; tmp = null;
                report(t0, "  ← 不再引用");
                for (int s = 0; s < seconds; s++) {
                    youngGarbage(50);
                    if (s % 10 == 9) report(t0, "  （只有年轻代回收）");
                    Thread.sleep(1000);
                }
                System.gc();
                Thread.sleep(1000);
                report(t0, "  ← System.gc() 之后");
            }
            case "direct-churn" -> {
                long n = 0;
                try {
                    for (int s = 0; s < seconds * 1000; s++) { ByteBuffer b = ByteBuffer.allocateDirect(1 << 20); b.put(0, (byte) 1); n++; }
                    System.out.println("申请并丢弃了 " + n + " 个 1 MB 的缓冲区，没有出错");
                    report(t0, "");
                } catch (OutOfMemoryError e) {
                    System.out.println("第 " + (n + 1) + " 个缓冲区申请失败：" + e);
                }
            }
            case "threads" -> {
                for (int s = 0; s < seconds; s++) {
                    try {
                        for (int i = 0; i < 20; i++) { ExecutorService one = Executors.newSingleThreadExecutor(); one.submit(() -> sink = "done"); keep.add(one); }
                    } catch (OutOfMemoryError e) {
                        System.out.println("已有 " + Thread.activeCount() + " 个线程时，新建线程失败：" + e);
                        System.exit(1);
                    }
                    if (s % 10 == 9) report(t0, "");
                    Thread.sleep(1000);
                }
            }
            case "zip" -> {
                byte[] in = new byte[8192], out = new byte[8192];
                for (int s = 0; s < seconds; s++) {
                    for (int i = 0; i < 100; i++) { Deflater d = new Deflater(); d.setInput(in); d.finish(); d.deflate(out); keep.add(d); }
                    if (s % 10 == 9) report(t0, "，Deflater " + keep.size() + " 个");
                    Thread.sleep(1000);
                }
            }
            case "zip-free" -> {
                byte[] in = new byte[8192], out = new byte[8192];
                List<Deflater> ds = new ArrayList<>();
                report(t0, "  ← 开始");
                for (int i = 0; i < 2000; i++) { Deflater d = new Deflater(); d.setInput(in); d.finish(); d.deflate(out); ds.add(d); }
                report(t0, "  ← 建了 2000 个 Deflater");
                for (Deflater d : ds) d.end();
                ds.clear();
                report(t0, "  ← 全部 end() 之后");
                Thread.sleep(seconds * 1000L);
                report(t0, "  ← 又过了一会儿");
            }
            default -> System.out.println("不认识的模式");
        }
        System.out.println("结束前停 " + Integer.getInteger("hold", 0) + " 秒");
        Thread.sleep(Integer.getInteger("hold", 0) * 1000L);
        System.exit(0);                                                  // threads 模式留下的线程不是守护线程，不主动退出进程就结束不了
    }
}
