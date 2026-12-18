import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.serialization.StringDeserializer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * 专题 9 实验：共享组（KIP-932）。同一 JVM 里起 n 个共享消费者（或普通消费者作对照）。
 * 用法：java ShareExp 模式 主题 组名 消费者数 每条处理毫秒 期望条数 [key=value ...]
 *   share  ：共享组，显式确认；value 以 "release" 开头的记录每次都释放，以 "reject" 开头的直接拒绝，
 *            以 "hang" 开头的第一次投递时不确认、睡过获取锁时限；其余接受
 *   classic：普通消费者组（对照），自动提交
 * 输出：总用时、各消费者处理条数、每条记录的投递次数分布、同一 key 的处理是否乱序
 */
public class ShareExp {
    static final long T0 = System.nanoTime();
    static double now() { return (System.nanoTime() - T0) / 1e9; }

    public static void main(String[] a) throws Exception {
        String mode = a[0], topic = a[1], group = a[2];
        int n = Integer.parseInt(a[3]), work = Integer.parseInt(a[4]), expect = Integer.parseInt(a[5]);
        Properties base = new Properties();
        base.put("bootstrap.servers", "localhost:9201,localhost:9202,localhost:9203");
        base.put("group.id", group);
        base.put("key.deserializer", StringDeserializer.class.getName());
        base.put("value.deserializer", StringDeserializer.class.getName());
        if (mode.equals("share")) base.put("share.acknowledgement.mode", "explicit");
        else base.put("auto.offset.reset", "earliest");
        for (int i = 6; i < a.length; i++) {
            String[] kv = a[i].split("=", 2);
            base.put(kv[0], kv[1]);
        }
        Map<String, Integer> perConsumer = new ConcurrentSkipListMap<>();
        Map<String, Integer> deliveries = new ConcurrentHashMap<>();     // 记录 value → 被交到消费者手里的次数
        Map<String, String> finalAck = new ConcurrentHashMap<>();
        List<String[]> processed = Collections.synchronizedList(new ArrayList<>()); // [时间, key, 序号]
        AtomicInteger done = new AtomicInteger();                        // 接受 + 拒绝的条数
        AtomicBoolean stop = new AtomicBoolean();
        Set<String> hung = ConcurrentHashMap.newKeySet();
        long lockMs = Long.parseLong(base.getProperty("x.lock.ms", "30000"));
        base.remove("x.lock.ms");
        List<Thread> ts = new ArrayList<>();
        for (int c = 0; c < n; c++) {
            String name = "c" + c;
            Thread t = new Thread(() -> {
                Properties p = new Properties();
                p.putAll(base);
                p.put("client.id", name);
                if (mode.equals("share")) {
                    try (KafkaShareConsumer<String, String> sc = new KafkaShareConsumer<>(p)) {
                        sc.subscribe(List.of(topic));
                        while (!stop.get()) {
                            ConsumerRecords<String, String> rs = sc.poll(Duration.ofMillis(200));
                            for (ConsumerRecord<String, String> r : rs) {
                                String v = r.value();
                                deliveries.merge(v, 1, Integer::sum);
                                if (v.startsWith("hang") && hung.add(v)) {
                                    // 第一次拿到它时不确认，睡过获取锁时限，模拟处理卡住
                                    sleep(lockMs + 3000);
                                    try { sc.acknowledge(r, AcknowledgeType.ACCEPT); } catch (Exception e) {
                                        finalAck.put(v + "（卡住的那次确认）", e.getClass().getSimpleName());
                                    }
                                    continue;
                                }
                                sleep(work);
                                AcknowledgeType at = v.startsWith("release") ? AcknowledgeType.RELEASE
                                        : v.startsWith("reject") ? AcknowledgeType.REJECT : AcknowledgeType.ACCEPT;
                                sc.acknowledge(r, at);
                                finalAck.put(v, at.toString());
                                if (at != AcknowledgeType.RELEASE) {
                                    perConsumer.merge(name, 1, Integer::sum);
                                    processed.add(new String[]{String.valueOf(now()), String.valueOf(r.key()), v});
                                    done.incrementAndGet();
                                }
                            }
                            try { sc.commitSync(); } catch (Exception e) { }
                        }
                    }
                } else {
                    try (KafkaConsumer<String, String> kc = new KafkaConsumer<>(p)) {
                        kc.subscribe(List.of(topic));
                        while (!stop.get()) {
                            for (ConsumerRecord<String, String> r : kc.poll(Duration.ofMillis(200))) {
                                sleep(work);
                                deliveries.merge(r.value(), 1, Integer::sum);
                                perConsumer.merge(name, 1, Integer::sum);
                                processed.add(new String[]{String.valueOf(now()), String.valueOf(r.key()), r.value()});
                                done.incrementAndGet();
                            }
                        }
                    }
                }
            });
            t.start();
            ts.add(t);
        }
        double start = now();
        double firstDone = -1;
        long deadline = System.nanoTime() + 240_000_000_000L;
        int expectDone = expect;
        while (done.get() < expectDone && System.nanoTime() < deadline) {
            if (firstDone < 0 && done.get() > 0) firstDone = now();
            Thread.sleep(20);
        }
        double end = now();
        Thread.sleep(lockMs > 30000 ? 1000 : 2000);
        stop.set(true);
        for (Thread t : ts) t.join();
        System.out.printf("模式=%s 消费者=%d 每条=%dms：完成 %d/%d 条，从第一条处理完到全部完成用时 %.1f 秒（从启动算起 %.1f 秒）%n", mode, n, work, done.get(), expect, end - firstDone, end - start);
        System.out.println("各消费者处理条数：" + perConsumer);
        Map<Integer, Integer> hist = new TreeMap<>();
        for (int d : deliveries.values()) hist.merge(d, 1, Integer::sum);
        System.out.println("投递次数分布（次数=记录条数）：" + hist);
        for (String k : new TreeSet<>(deliveries.keySet()))
            if (!k.matches("\\d+.*")) System.out.printf("  特殊记录 %s：投递 %d 次，最后一次确认 %s%n", k, deliveries.get(k), finalAck.get(k));
        finalAck.forEach((k, v) -> { if (k.contains("卡住")) System.out.println("  " + k + "：" + v); });
        // 同一 key 的处理顺序：按完成时间排序后，看序号是否递增
        Map<String, Integer> last = new HashMap<>();
        int inversions = 0, total = 0;
        List<String[]> pl = new ArrayList<>(processed);
        pl.sort(Comparator.comparingDouble(x -> Double.parseDouble(x[0])));
        for (String[] x : pl) {
            if (!x[2].matches("\\d+")) continue;
            int seq = Integer.parseInt(x[2]);
            Integer prev = last.get(x[1]);
            if (prev != null) { total++; if (seq < prev) inversions++; }
            last.put(x[1], Math.max(prev == null ? -1 : prev, seq));
        }
        System.out.printf("同一 key 相邻两次处理中，后处理的序号更小（乱序）：%d / %d%n", inversions, total);
    }

    static void sleep(long ms) { if (ms > 0) try { Thread.sleep(ms); } catch (InterruptedException e) { } }
}
