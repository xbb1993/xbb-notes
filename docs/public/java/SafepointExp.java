// 专题 2 实验：“让所有线程停下来”本身要花多久（到达安全点的时间）
// 三个线程：计算线程跑一个很长的循环；心跳线程每 1 ms 记一次时间，统计最大间隔；主线程每隔一会儿要求一次 GC
// 用法：java -Xlog:safepoint -cp out SafepointExp <loop|copy>
public class SafepointExp {
    static volatile long sink;
    static volatile boolean stop;

    // int 计数的循环，循环体里没有方法调用
    static long spin() {
        long s = 1;
        for (int i = 0; i < Integer.MAX_VALUE; i++) s = s * 31 + (i ^ (s >>> 7));
        return s;
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "loop";
        Thread worker;
        if (mode.equals("loop")) {
            worker = new Thread(() -> { while (!stop) sink = spin(); }, "compute");
        } else {                                                      // 反复整块复制一个 1 GB 的数组
            byte[] src = new byte[1 << 30], dst = new byte[1 << 30];
            worker = new Thread(() -> { while (!stop) { System.arraycopy(src, 0, dst, 0, src.length); sink = dst[12345]; } }, "copy");
        }
        long[] maxGap = new long[1];
        Thread heartbeat = new Thread(() -> {
            long last = System.nanoTime();
            while (!stop) {
                try { Thread.sleep(1); } catch (InterruptedException e) { return; }
                long now = System.nanoTime();
                if (now - last > maxGap[0]) maxGap[0] = now - last;
                last = now;
            }
        }, "heartbeat");
        worker.setDaemon(true); worker.start();
        Thread.sleep(3000);                                           // 等循环被即时编译器编译成机器码
        heartbeat.start();
        Thread.sleep(200);
        for (int i = 0; i < 5; i++) {
            Thread.sleep(700);
            long t0 = System.nanoTime();
            System.gc();
            System.out.printf("第 %d 次 System.gc() 调用耗时 %.0f ms%n", i + 1, (System.nanoTime() - t0) / 1e6);
        }
        stop = true; heartbeat.join();
        System.out.printf("心跳线程本该每 1 ms 走一步，实际最大间隔 %.0f ms%n", maxGap[0] / 1e6);
    }
}
