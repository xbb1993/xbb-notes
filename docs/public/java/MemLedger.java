// 专题 1 实验：给一个 Java 进程做内存账本（数据全部虚构）
// 依次做四件事，每做完一件打印一次进程的 RSS：往堆里放读数对象、启动线程、申请直接内存、加载类
import java.lang.invoke.MethodHandles;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

public class MemLedger {
    static final class Reading {
        final String meter; final long ts; final double kwh;
        Reading(String meter, long ts, double kwh) { this.meter = meter; this.ts = ts; this.kwh = kwh; }
    }
    public static class Template { public int add(int x) { return x + 1; } }

    static long rssMb() throws Exception {
        for (String l : Files.readAllLines(Path.of("/proc/self/status")))
            if (l.startsWith("VmRSS:")) return Long.parseLong(l.replaceAll("\\D+", "")) / 1024;
        return -1;
    }
    static long usedMb() { Runtime r = Runtime.getRuntime(); return (r.totalMemory() - r.freeMemory()) >> 20; }
    static void report(String step) throws Exception {
        System.out.printf("%-34s RSS = %4d MB，堆已用 = %3d MB%n", step, rssMb(), usedMb());
    }

    public static void main(String[] args) throws Exception {
        int heapMb = Integer.getInteger("heapMb", 180), threads = Integer.getInteger("threads", 200);
        int directMb = Integer.getInteger("directMb", 200), classes = Integer.getInteger("classes", 5000);
        report("启动后");

        List<Reading> keep = new ArrayList<>();                       // 1) 堆
        for (long i = 0; usedMb() < heapMb; ) {
            for (int k = 0; k < 50_000; k++, i++) keep.add(new Reading("m" + i, 1_800_000_000_000L + i, 1000.5 + i));
        }
        report("堆里放了 " + keep.size() + " 条读数");

        CountDownLatch never = new CountDownLatch(1);                 // 2) 线程
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> { try { never.await(); } catch (InterruptedException e) { } }, "worker-" + i);
            t.setDaemon(true); t.start();
        }
        Thread.sleep(500);
        report("再启动 " + threads + " 个线程");

        List<ByteBuffer> bufs = new ArrayList<>();                    // 3) 直接内存
        for (int i = 0; i < directMb; i++) bufs.add(ByteBuffer.allocateDirect(1 << 20));
        report("再申请 " + directMb + " MB 直接内存");

        byte[] bytes = MemLedger.class.getResourceAsStream("MemLedger$Template.class").readAllBytes();
        MethodHandles.Lookup lookup = MethodHandles.lookup();         // 4) 类
        List<Class<?>> loaded = new ArrayList<>();
        for (int i = 0; i < classes; i++) loaded.add(lookup.defineHiddenClass(bytes, false).lookupClass());
        report("再加载 " + classes + " 个类");

        System.out.println("READY pid=" + ProcessHandle.current().pid());
        Thread.sleep(Long.getLong("holdMs", 120_000));
        System.out.println(keep.size() + bufs.size() + loaded.size());
    }
}
