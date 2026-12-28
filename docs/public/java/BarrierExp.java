import java.lang.management.ManagementFactory;

/**
 * 专题 4：一次引用赋值，在不同收集器下要多花多少。
 * 先建 200 万个小对象并让它们进入老年代，然后反复做三种操作（循环里不创建对象，所以不会触发回收）：
 *   1) 写一个 long 字段（没有写屏障，作对照）
 *   2) 把引用指向相邻的对象（多半在同一个 Region 里）
 *   3) 把引用指向随机的对象（多半在别的 Region 里）
 * 用法：java -Xms1g -Xmx1g -XX:+UseParallelGC BarrierExp ，换成 -XX:+UseG1GC、-XX:+UseZGC、-XX:+UseSerialGC 各跑一遍
 */
public class BarrierExp {
    static final class Node { Node ref; long v; }

    static final int N = Integer.getInteger("nodes", 2_000_000);
    static final long OPS = Long.getLong("ops", 200_000_000L);

    static long prim(Node[] nodes) {
        long x = 88172645463325252L, t = System.nanoTime();
        for (long k = 0; k < OPS; k++) {
            x ^= x << 13; x ^= x >>> 7; x ^= x << 17;
            int i = (int) ((x >>> 33) % N), j = (int) ((x >>> 11) % N);
            Node a = nodes[i], b = nodes[j];
            a.v = (a != b) ? k : -k;
        }
        return System.nanoTime() - t;
    }

    static long near(Node[] nodes) {
        long x = 88172645463325252L, t = System.nanoTime();
        for (long k = 0; k < OPS; k++) {
            x ^= x << 13; x ^= x >>> 7; x ^= x << 17;
            int i = (int) ((x >>> 33) % N);
            Node a = nodes[i], b = nodes[i ^ 1];
            a.ref = b;
        }
        return System.nanoTime() - t;
    }

    static long far(Node[] nodes) {
        long x = 88172645463325252L, t = System.nanoTime();
        for (long k = 0; k < OPS; k++) {
            x ^= x << 13; x ^= x >>> 7; x ^= x << 17;
            int i = (int) ((x >>> 33) % N), j = (int) ((x >>> 11) % N);
            Node a = nodes[i], b = nodes[j];
            a.ref = b;
        }
        return System.nanoTime() - t;
    }

    public static void main(String[] args) {
        Node[] nodes = new Node[N];
        for (int i = 0; i < N; i++) nodes[i] = new Node();
        System.gc();
        System.gc();
        var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        String[] names = {"写 long 字段（对照）", "引用指向相邻对象", "引用指向随机对象"};
        double[] best = {1e9, 1e9, 1e9}, cpuAtBest = new double[3];
        for (int round = 0; round < 5; round++) {
            for (int v = 0; v < 3; v++) {
                long c0 = os.getProcessCpuTime();
                long ns = v == 0 ? prim(nodes) : v == 1 ? near(nodes) : far(nodes);
                double per = (double) ns / OPS, cpu = (double) (os.getProcessCpuTime() - c0) / OPS;
                if (round > 0 && per < best[v]) { best[v] = per; cpuAtBest[v] = cpu; }
            }
        }
        for (int v = 0; v < 3; v++)
            System.out.printf("%s：每次 %.2f 纳秒（整个进程耗 CPU %.2f 纳秒）%n", names[v], best[v], cpuAtBest[v]);
    }
}
