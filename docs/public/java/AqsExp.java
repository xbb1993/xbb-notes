import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.AbstractQueuedSynchronizer;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;

/**
 * 专题 10 实验：抢不到锁的线程放在哪、怎么叫醒（所有名称和数据均为虚构）。
 *
 *   java AqsExp park                         park / unpark 的"许可"：先叫醒、后挂起会怎样
 *   java AqsExp locks <spin|mutex|reentrant|fair|sync> <线程数> <锁内工作量> <锁外工作量>
 *                                            几种锁的吞吐、挂起次数、锁在线程之间换手的次数
 *   java AqsExp queue <nonfair|fair>         排队的顺序，以及刚释放就再抢会不会插到排队者前面
 *   java AqsExp interrupt                    等锁时能不能被中断、能不能超时放弃
 *   java AqsExp cond                         Condition：signal 之后，等待的线程什么时候才继续
 *   java AqsExp rw <sync|reentrant|rwlock|stamped> <线程数> <读的工作量>   只有读的时候，几种锁的吞吐
 *   java AqsExp rwrules                      读写锁：读锁升级成写锁、写锁降级成读锁、写线程要等多久
 *   java AqsExp sem                          Semaphore：同时最多几个线程在里面
 *   java AqsExp deadlock <sync|lock|ordered> 两把锁、两个线程、顺序相反；ordered 是按同一顺序加锁的对照
 *   java AqsExp dump                         摆一个现场供线程转储观察（等 ReentrantLock、等 Condition、等阻塞队列）
 *
 * 可调：-Dseconds=运行秒数（locks、rw，默认 3）  -Dhold=现场保持的秒数（deadlock、dump）
 */
public class AqsExp {
    static final int SECONDS = Integer.getInteger("seconds", 3);
    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
    static long ctxSwitches() {                           // 本线程主动让出 CPU 的次数（挂起一次算一次）
        try { for (String l : Files.readAllLines(Path.of("/proc/thread-self/status"))) if (l.startsWith("voluntary_ctxt_switches")) return Long.parseLong(l.split("\\s+")[1]); }
        catch (Exception e) { }
        return -1;
    }
    static long burn(long x, int k) { for (int i = 0; i < k; i++) { x ^= x << 13; x ^= x >>> 7; x ^= x << 17; } return x; }
    static volatile long sink;

    // ---------------------------------------------------------------- park
    static void park() throws Exception {
        long t0 = System.nanoTime();
        LockSupport.unpark(Thread.currentThread());        // 先"叫醒"自己：其实是存下一张许可
        LockSupport.park();                                // 再挂起：有许可，立刻返回
        System.out.printf("  先 unpark 再 park：park 在 %.2f 毫秒后返回（许可被用掉了）%n", (System.nanoTime() - t0) / 1e6);
        t0 = System.nanoTime();
        LockSupport.parkNanos(200_000_000L);               // 许可已经用掉，这次真的挂起，到 200 毫秒超时
        System.out.printf("  紧接着再 park（限时 200 毫秒）：%.0f 毫秒后返回%n", (System.nanoTime() - t0) / 1e6);
        LockSupport.unpark(Thread.currentThread()); LockSupport.unpark(Thread.currentThread());   // 连着两次 unpark，许可也只有一张
        LockSupport.park(); t0 = System.nanoTime(); LockSupport.parkNanos(200_000_000L);
        System.out.printf("  连续 unpark 两次之后：第一次 park 立刻返回，第二次 park 等了 %.0f 毫秒（许可不累加）%n", (System.nanoTime() - t0) / 1e6);
        Thread t = new Thread(() -> {
            long s = System.nanoTime(); LockSupport.park();
            System.out.printf("  被中断的 park：%.0f 毫秒后返回，不抛异常，中断标志是 %s%n", (System.nanoTime() - s) / 1e6, Thread.currentThread().isInterrupted());
        });
        t.start(); sleep(100); System.out.println("  挂起中的线程状态：" + t.getState()); t.interrupt(); t.join();
    }

    // ---------------------------------------------------------------- locks
    interface L { void lock(); void unlock(); }
    /** 最朴素的锁：抢不到就原地转 */
    static final class SpinLock implements L {
        final AtomicBoolean held = new AtomicBoolean();
        public void lock() { for (;;) { if (!held.get() && held.compareAndSet(false, true)) return; Thread.onSpinWait(); } }
        public void unlock() { held.set(false); }
    }
    /** 用 AQS 搭的最小的锁：只写"怎样算抢到"和"怎样算释放"，排队、挂起、叫醒都由 AQS 做 */
    static final class Mutex extends AbstractQueuedSynchronizer implements L {
        @Override protected boolean tryAcquire(int unused) {
            if (compareAndSetState(0, 1)) { setExclusiveOwnerThread(Thread.currentThread()); return true; }
            return false;
        }
        @Override protected boolean tryRelease(int unused) { setExclusiveOwnerThread(null); setState(0); return true; }
        public void lock() { acquire(1); }
        public void unlock() { release(1); }
    }
    static final class RL implements L {
        final ReentrantLock lock; RL(boolean fair) { lock = new ReentrantLock(fair); }
        public void lock() { lock.lock(); } public void unlock() { lock.unlock(); }
    }
    static final Object MONITOR = new Object();

    static void locks(String kind, int threads, int inside, int outside) throws Exception {
        L lock = switch (kind) { case "spin" -> new SpinLock(); case "mutex" -> new Mutex(); case "reentrant" -> new RL(false); case "fair" -> new RL(true); case "sync" -> null; default -> throw new IllegalArgumentException(kind); };
        long[] ops = new long[threads], sw = new long[threads], cpu = new long[threads], usr = new long[threads];
        long[] shared = {0}; int[] last = {-1}; long[] handoffs = {0};          // 都由这把锁保护
        long deadline = System.nanoTime() + SECONDS * 1_000_000_000L;
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        Thread[] ts = new Thread[threads];
        for (int k = 0; k < threads; k++) {
            int id = k;
            ts[k] = new Thread(() -> {
                long x = 88172645463325252L + id, n = 0, s0 = ctxSwitches();
                while (System.nanoTime() < deadline) {
                    for (int rep = 0; rep < 16; rep++) {
                        x = burn(x, outside);
                        if (lock == null) {
                            synchronized (MONITOR) { shared[0] += burn(x, inside) & 1; if (last[0] != id) { last[0] = id; handoffs[0]++; } }
                        } else {
                            lock.lock();
                            try { shared[0] += burn(x, inside) & 1; if (last[0] != id) { last[0] = id; handoffs[0]++; } }
                            finally { lock.unlock(); }
                        }
                        n++;
                    }
                }
                ops[id] = n; sw[id] = ctxSwitches() - s0; cpu[id] = bean.getCurrentThreadCpuTime(); usr[id] = bean.getCurrentThreadUserTime();
            }, "w" + k);
        }
        for (Thread t : ts) t.start();
        for (Thread t : ts) t.join();
        long total = 0, switches = 0, c = 0, u = 0, min = Long.MAX_VALUE, max = 0;
        for (int k = 0; k < threads; k++) { total += ops[k]; switches += sw[k]; c += cpu[k]; u += usr[k]; min = Math.min(min, ops[k]); max = Math.max(max, ops[k]); }
        System.out.printf("%-9s %d 个线程，锁内 %d、锁外 %d：每秒 %,d 次；各线程 %,d～%,d 次；挂起 %,d 次；锁换手 %,d 次（平均连续 %.1f 次才换一个线程）；CPU 用户态 %.1f 秒、内核态 %.1f 秒%n",
                kind, threads, inside, outside, total / SECONDS, min, max, switches, handoffs[0], total / (double) Math.max(1, handoffs[0]), u / 1e9, (c - u) / 1e9);
    }

    // ---------------------------------------------------------------- queue
    static final class VisibleLock extends ReentrantLock {
        VisibleLock(boolean fair) { super(fair); }
        List<String> waiting() {                             // 队列里的线程，从队头到队尾
            List<String> names = new ArrayList<>(); for (Thread t : getQueuedThreads()) names.add(t.getName());
            Collections.reverse(names); return names;        // getQueuedThreads 是从队尾往前数的
        }
    }
    static void queue(String kind) throws Exception {
        boolean fair = kind.equals("fair");
        int barged = 0, rounds = 20; String sample = null;
        for (int round = 0; round < rounds; round++) {
            VisibleLock lock = new VisibleLock(fair);
            List<String> order = Collections.synchronizedList(new ArrayList<>());
            lock.lock();                                     // 主线程先拿着锁
            Thread[] ts = new Thread[3];
            for (int i = 0; i < 3; i++) {
                String name = "t" + (i + 1);
                ts[i] = new Thread(() -> { lock.lock(); try { order.add(name); } finally { lock.unlock(); } }, name);
                ts[i].start();
                while (lock.getQueueLength() < i + 1) Thread.onSpinWait();   // 等它排进队列再启动下一个
            }
            if (round == 0) {
                sleep(50);
                System.out.printf("  主线程持有锁时，队列里从头到尾是 %s，它们的状态：%s、%s、%s%n", lock.waiting(), ts[0].getState(), ts[1].getState(), ts[2].getState());
            }
            lock.unlock();                                   // 释放：叫醒队头的 t1
            lock.lock();                                     // 马上再抢一次
            try { order.add("main"); } finally { lock.unlock(); }
            for (Thread t : ts) t.join();
            if (order.get(0).equals("main")) barged++;
            if (round == 0) sample = order.toString();
        }
        System.out.printf("  %s：主线程释放后立刻再加锁，第一轮拿到锁的先后是 %s；%d 轮里主线程插到排队者前面 %d 次%n", fair ? "公平锁" : "非公平锁（默认）", sample, rounds, barged);
    }

    // ---------------------------------------------------------------- interrupt
    static void interrupt() throws Exception {
        ReentrantLock lock = new ReentrantLock(); long[] interruptedAt = {0};
        lock.lock();
        Thread a = new Thread(() -> {
            try { lock.lockInterruptibly(); lock.unlock(); System.out.println("  （不该走到这里）"); }
            catch (InterruptedException e) { long late = System.nanoTime() - interruptedAt[0]; System.out.printf("  lockInterruptibly 的线程在 interrupt 之后 %.2f 毫秒收到 InterruptedException，不再等了%n", late / 1e6); }
        }, "interruptible-waiter");
        a.start(); sleep(200);
        System.out.println("  等锁的线程状态 " + a.getState() + "，对它调用 interrupt");
        interruptedAt[0] = System.nanoTime(); a.interrupt(); a.join();
        Thread b = new Thread(() -> {
            long s = System.nanoTime();
            try { boolean ok = lock.tryLock(300, TimeUnit.MILLISECONDS); System.out.printf("  tryLock(300 毫秒)：等了 %.0f 毫秒，返回 %s%n", (System.nanoTime() - s) / 1e6, ok); if (ok) lock.unlock(); }
            catch (InterruptedException e) { }
        }, "timed-waiter");
        b.start(); b.join();
        Thread c = new Thread(() -> System.out.println("  tryLock()（不带时间）：立刻返回 " + lock.tryLock()), "try-once");
        c.start(); c.join();
        lock.unlock();
    }

    // ---------------------------------------------------------------- cond
    static void cond() throws Exception {
        ReentrantLock lock = new ReentrantLock(); Condition notEmpty = lock.newCondition(); long t0 = System.nanoTime();
        Thread waiter = new Thread(() -> {
            lock.lock();
            try { notEmpty.awaitUninterruptibly(); System.out.printf("  第 %4.0f 毫秒：等待的线程从 await 返回%n", (System.nanoTime() - t0) / 1e6); }
            finally { lock.unlock(); }
        }, "waiter");
        waiter.start(); sleep(100);
        System.out.println("  等待的线程进入 await 之后，状态是 " + waiter.getState());
        lock.lock();
        try {
            notEmpty.signal();
            System.out.printf("  第 %4.0f 毫秒：通知的线程调用了 signal，接着在锁里又忙了约 300 毫秒%n", (System.nanoTime() - t0) / 1e6);
            sleep(150); System.out.println("  这期间等待的线程状态是 " + waiter.getState() + "，锁的队列里有 " + lock.getQueueLength() + " 个线程"); sleep(150);
            System.out.printf("  第 %4.0f 毫秒：通知的线程释放锁%n", (System.nanoTime() - t0) / 1e6);
        } finally { lock.unlock(); }
        waiter.join();
        lock.lock();
        try {
            notEmpty.signal();                              // 没有人在等的时候 signal
            long t1 = System.nanoTime(); boolean signalled = notEmpty.await(500, TimeUnit.MILLISECONDS);
            System.out.printf("  没有人在等的时候 signal 一次，然后再 await(500 毫秒)：等了 %.0f 毫秒，%s%n", (System.nanoTime() - t1) / 1e6, signalled ? "被叫醒" : "超时返回（那次 signal 没有被记住）");
        } finally { lock.unlock(); }
    }

    // ---------------------------------------------------------------- rw
    static void rw(String kind, int threads, int readWork) throws Exception {
        ReentrantLock rl = new ReentrantLock(); ReentrantReadWriteLock rwl = new ReentrantReadWriteLock(); StampedLock sl = new StampedLock();
        long[] tariff = new long[64]; for (int i = 0; i < tariff.length; i++) tariff[i] = i * 31L;   // 被保护的数据：一张小电价表，只读
        int mode = switch (kind) { case "sync" -> 0; case "reentrant" -> 1; case "rwlock" -> 2; case "stamped" -> 3; default -> throw new IllegalArgumentException(kind); };
        long[] ops = new long[threads];
        long deadline = System.nanoTime() + SECONDS * 1_000_000_000L;
        Thread[] ts = new Thread[threads];
        for (int k = 0; k < threads; k++) {
            int id = k;
            ts[k] = new Thread(() -> {
                long x = 88172645463325252L + id, n = 0, acc = 0;
                while (System.nanoTime() < deadline) {
                    for (int rep = 0; rep < 16; rep++) {
                        x ^= x << 13; x ^= x >>> 7; x ^= x << 17; int i = (int) (x >>> 58);
                        if (mode == 0) { synchronized (MONITOR) { acc += tariff[i] + burn(x, readWork); } }
                        else if (mode == 1) { rl.lock(); try { acc += tariff[i] + burn(x, readWork); } finally { rl.unlock(); } }
                        else if (mode == 2) { rwl.readLock().lock(); try { acc += tariff[i] + burn(x, readWork); } finally { rwl.readLock().unlock(); } }
                        else {
                            long stamp = sl.tryOptimisticRead();           // 乐观读：不加锁，只记下一个版本号
                            long v = tariff[i] + burn(x, readWork);
                            if (!sl.validate(stamp)) {                     // 读的过程中有人写过：改用真正的读锁重读
                                stamp = sl.readLock(); try { v = tariff[i] + burn(x, readWork); } finally { sl.unlockRead(stamp); }
                            }
                            acc += v;
                        }
                        n++;
                    }
                }
                ops[id] = n; sink = acc;
            });
        }
        for (Thread t : ts) t.start();
        for (Thread t : ts) t.join();
        long total = 0; for (long o : ops) total += o;
        System.out.printf("%-9s %d 个线程只读，每次读的工作量 %d：每秒 %,d 次%n", kind, threads, readWork, total / SECONDS);
    }

    // ---------------------------------------------------------------- rwrules
    static void rwrules() throws Exception {
        ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
        rw.readLock().lock();
        long s = System.nanoTime(); boolean up = rw.writeLock().tryLock(300, TimeUnit.MILLISECONDS);
        System.out.printf("  持有读锁时再要写锁（限时 300 毫秒）：等了 %.0f 毫秒，返回 %s（不限时就永远等下去）%n", (System.nanoTime() - s) / 1e6, up);
        rw.readLock().unlock();
        rw.writeLock().lock(); rw.readLock().lock(); rw.writeLock().unlock();
        System.out.printf("  持有写锁时再要读锁，然后放掉写锁：成功，现在读锁被持有 %d 次、写锁%s被持有%n", rw.getReadLockCount(), rw.isWriteLocked() ? "" : "没有");
        rw.readLock().unlock();

        // 两个读线程轮流、有重叠地持有读锁，读锁从不空出来；中途来一个写线程，看它要等多久
        AtomicBoolean stop = new AtomicBoolean(); AtomicInteger readsAfterWriterCame = new AtomicInteger(); AtomicBoolean writerWaiting = new AtomicBoolean();
        Thread[] readers = new Thread[2];
        for (int i = 0; i < 2; i++) {
            int id = i;
            readers[i] = new Thread(() -> {
                sleep(id * 10L);                             // 错开，让两个读线程的持有时间互相重叠
                while (!stop.get()) {
                    rw.readLock().lock();
                    try { if (writerWaiting.get()) readsAfterWriterCame.incrementAndGet(); sleep(20); } finally { rw.readLock().unlock(); }
                }
            }, "reader-" + i);
            readers[i].start();
        }
        sleep(200);
        long t0 = System.nanoTime(); writerWaiting.set(true);
        rw.writeLock().lock();
        double waited = (System.nanoTime() - t0) / 1e6; writerWaiting.set(false);
        rw.writeLock().unlock(); stop.set(true);
        for (Thread r : readers) r.join();
        System.out.printf("  两个读线程重叠地持有读锁（每次 20 毫秒）时来了一个写线程：等了 %.0f 毫秒拿到写锁；它排队期间又有 %d 次读锁被批准%n", waited, readsAfterWriterCame.get());
    }

    // ---------------------------------------------------------------- sem
    static void sem() throws Exception {
        Semaphore permits = new Semaphore(3);                // 同时最多 3 个调用
        AtomicInteger inside = new AtomicInteger(), maxInside = new AtomicInteger();
        Thread[] ts = new Thread[8]; long t0 = System.nanoTime();
        for (int i = 0; i < ts.length; i++) {
            ts[i] = new Thread(() -> {
                for (int k = 0; k < 5; k++) {
                    try { permits.acquire(); } catch (InterruptedException e) { return; }
                    try { int now = inside.incrementAndGet(); maxInside.accumulateAndGet(now, Math::max); sleep(20); inside.decrementAndGet(); }
                    finally { permits.release(); }
                }
            });
            ts[i].start();
        }
        for (Thread t : ts) t.join();
        System.out.printf("  8 个线程各做 5 次、每次 20 毫秒的调用，Semaphore(3)：同时在里面的最多 %d 个，总共用了 %.0f 毫秒（40 次 × 20 毫秒 ÷ 3 ≈ 267）%n", maxInside.get(), (System.nanoTime() - t0) / 1e6);
    }

    // ---------------------------------------------------------------- deadlock
    static final class MeterTable { }                     // 给锁对象单独定义类，转储里好认
    static final class TariffTable { }
    static void deadlock(String kind) throws Exception {
        Object meterMonitor = new MeterTable(), tariffMonitor = new TariffTable();
        ReentrantLock meterLock = new ReentrantLock(), tariffLock = new ReentrantLock();
        CountDownLatch bothHold = new CountDownLatch(2), go = new CountDownLatch(1), done = new CountDownLatch(2);
        boolean ordered = kind.equals("ordered");
        Thread a = new Thread(() -> {                        // 结算：先锁电表状态表，再锁电价表
            try {
                if (kind.equals("sync")) { synchronized (meterMonitor) { bothHold.countDown(); go.await(); synchronized (tariffMonitor) { } } }
                else { meterLock.lock(); try { bothHold.countDown(); go.await(); tariffLock.lock(); tariffLock.unlock(); } finally { meterLock.unlock(); } }
                done.countDown();
            } catch (InterruptedException e) { }
        }, "settle-worker");
        Thread b = new Thread(() -> {                        // 刷新电价：先锁电价表，再锁电表状态表（顺序相反）；ordered 时改成同样的顺序
            try {
                if (kind.equals("sync")) { synchronized (tariffMonitor) { bothHold.countDown(); go.await(); synchronized (meterMonitor) { } } }
                else if (ordered) { bothHold.countDown(); go.await(); meterLock.lock(); try { tariffLock.lock(); tariffLock.unlock(); } finally { meterLock.unlock(); } }
                else { tariffLock.lock(); try { bothHold.countDown(); go.await(); meterLock.lock(); meterLock.unlock(); } finally { tariffLock.unlock(); } }
                done.countDown();
            } catch (InterruptedException e) { }
        }, "tariff-refresher");
        a.setDaemon(true); b.setDaemon(true); a.start(); b.start();
        bothHold.await(); go.countDown();                    // 两边各拿到第一把锁之后，再同时去要第二把
        if (done.await(1, TimeUnit.SECONDS)) { System.out.println("  两个线程都按同一个顺序加锁：都正常结束"); return; }
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        long[] ids = bean.findDeadlockedThreads();           // 程序自己也能查：返回互相等待的线程
        System.out.println("  1 秒后两个线程都没结束。ThreadMXBean.findDeadlockedThreads() 找到 " + (ids == null ? 0 : ids.length) + " 个线程：");
        if (ids != null) for (ThreadInfo info : bean.getThreadInfo(ids, true, true))
            System.out.printf("    %s 状态 %s，在等 %s，它被 %s 持有%n", info.getThreadName(), info.getThreadState(), info.getLockName().replaceAll("@.*", ""), info.getLockOwnerName());
        System.out.println("READY pid=" + ProcessHandle.current().pid());
        sleep(Integer.getInteger("hold", 0) * 1000L);
    }

    // ---------------------------------------------------------------- dump
    static void dump() throws Exception {
        ReentrantLock tableLock = new ReentrantLock(); Condition flushed = tableLock.newCondition();
        ArrayBlockingQueue<String> pending = new ArrayBlockingQueue<>(16);
        CountDownLatch held = new CountDownLatch(1);
        Thread holder = new Thread(() -> { tableLock.lock(); try { held.countDown(); sleep(4000); } finally { tableLock.unlock(); } }, "flush-holder");
        Thread condWaiter = new Thread(() -> { tableLock.lock(); try { flushed.awaitUninterruptibly(); } finally { tableLock.unlock(); } }, "flush-listener");
        condWaiter.setDaemon(true); condWaiter.start(); sleep(100);       // 它先拿到锁，进入 await 时把锁放掉
        holder.start(); held.await();
        for (int i = 1; i <= 2; i++) new Thread(() -> { tableLock.lock(); try { sleep(10); } finally { tableLock.unlock(); } }, "update-waiter-" + i).start();
        Thread consumer = new Thread(() -> { try { pending.take(); } catch (InterruptedException e) { } }, "queue-consumer");   // 队列是空的，take 会一直等
        consumer.setDaemon(true); consumer.start();
        sleep(200);
        System.out.println("READY pid=" + ProcessHandle.current().pid());
        sleep(Integer.getInteger("hold", 8) * 1000L);
    }

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "park" -> park();
            case "locks" -> locks(a[1], Integer.parseInt(a[2]), Integer.parseInt(a[3]), Integer.parseInt(a[4]));
            case "queue" -> queue(a[1]);
            case "interrupt" -> interrupt();
            case "cond" -> cond();
            case "rw" -> rw(a[1], Integer.parseInt(a[2]), Integer.parseInt(a[3]));
            case "rwrules" -> rwrules();
            case "sem" -> sem();
            case "deadlock" -> deadlock(a[1]);
            case "dump" -> dump();
            default -> System.out.println("用法见文件头部注释");
        }
        System.exit(0);
    }
}
