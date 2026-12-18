import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.*;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * 专题 11 实验：复制与确认。
 *   java ReplExp produce 主题 acks 秒数 每秒条数 确认清单文件 [k=v ...]
 *     按固定速率写入 value=序号（-Dstart=N 指定起始序号），记录每条是否被确认；每秒打印一行：已发、已确认、失败（按异常类型）
 *   java ReplExp hw 主题 秒数
 *     每 0.5 秒打印一次分区对消费者可见的末尾（高水位）
 *   java ReplExp verify 主题 确认清单文件
 *     从头读完整个主题，对照确认清单：被确认却不在主题里的（丢失）、没被确认却在主题里的
 */
public class ReplExp {
    static final String BS = "localhost:9201,localhost:9202,localhost:9203";
    static final long T0 = System.nanoTime();
    static double now() { return (System.nanoTime() - T0) / 1e9; }

    public static void main(String[] a) throws Exception {
        if (a[0].equals("produce")) produce(a); else if (a[0].equals("hw")) hw(a[1], Integer.parseInt(a[2])); else verify(a[1], a[2]);
    }

    static void produce(String[] a) throws Exception {
        String topic = a[1], acks = a[2], file = a[5];
        int secs = Integer.parseInt(a[3]), rate = Integer.parseInt(a[4]);
        Properties p = new Properties();
        p.put("bootstrap.servers", BS);
        p.put("acks", acks);
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        p.put("delivery.timeout.ms", "8000");
        p.put("request.timeout.ms", "3000");
        p.put("max.block.ms", "3000");
        if (!acks.equals("all")) p.put("enable.idempotence", "false");
        for (int i = 6; i < a.length; i++) { String[] kv = a[i].split("=", 2); p.put(kv[0], kv[1]); }
        Set<Integer> acked = ConcurrentHashMap.newKeySet();
        Map<String, AtomicInteger> errs = new ConcurrentSkipListMap<>();
        AtomicInteger sent = new AtomicInteger();
        try (KafkaProducer<String, String> pr = new KafkaProducer<>(p)) {
            long interval = 1_000_000_000L / rate, next = System.nanoTime();
            int seq = Integer.getInteger("start", 0), lastSec = 0;
            long end = System.nanoTime() + secs * 1_000_000_000L;
            while (System.nanoTime() < end) {
                final int s = seq++;
                try {
                    pr.send(new ProducerRecord<>(topic, "m1", String.valueOf(s)), (md, ex) -> {
                        if (ex == null) acked.add(s);
                        else errs.computeIfAbsent(ex.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet();
                    });
                    sent.incrementAndGet();
                } catch (Exception ex) {
                    errs.computeIfAbsent("send:" + ex.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet();
                }
                next += interval;
                long w = next - System.nanoTime();
                if (w > 0) Thread.sleep(w / 1_000_000, (int) (w % 1_000_000));
                int sec = (int) now();
                if (sec != lastSec) { lastSec = sec; System.out.printf("%3ds 已发 %d 已确认 %d 失败 %s%n", sec, sent.get(), acked.size(), errs); }
            }
            pr.flush();
        }
        System.out.printf("结束：已发 %d，已确认 %d，失败 %s%n", sent.get(), acked.size(), errs);
        List<Integer> l = new ArrayList<>(acked); Collections.sort(l);
        StringBuilder sb = new StringBuilder(); for (int x : l) sb.append(x).append('\n');
        Files.writeString(Path.of(file), sb.toString());
    }

    static void hw(String topic, int secs) throws Exception {
        Properties p = new Properties();
        p.put("bootstrap.servers", BS);
        p.put("key.deserializer", StringDeserializer.class.getName());
        p.put("value.deserializer", StringDeserializer.class.getName());
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(p)) {
            TopicPartition tp = new TopicPartition(topic, 0);
            long end = System.nanoTime() + secs * 1_000_000_000L;
            while (System.nanoTime() < end) {
                try { System.out.printf("%5.1fs 高水位 %d%n", now(), c.endOffsets(List.of(tp), Duration.ofSeconds(2)).get(tp)); }
                catch (Exception e) { System.out.printf("%5.1fs 取不到：%s%n", now(), e.getClass().getSimpleName()); }
                Thread.sleep(500);
            }
        }
    }

    static void verify(String topic, String file) throws Exception {
        Set<Integer> acked = new HashSet<>();
        for (String s : Files.readAllLines(Path.of(file))) if (!s.isBlank()) acked.add(Integer.parseInt(s));
        Properties p = new Properties();
        p.put("bootstrap.servers", BS);
        p.put("key.deserializer", StringDeserializer.class.getName());
        p.put("value.deserializer", StringDeserializer.class.getName());
        Set<Integer> present = new HashSet<>();
        int[] dups = {0};
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(p)) {
            List<TopicPartition> tps = new ArrayList<>();
            c.partitionsFor(topic).forEach(pi -> tps.add(new TopicPartition(topic, pi.partition())));
            c.assign(tps); c.seekToBeginning(tps);
            Map<TopicPartition, Long> endOff = c.endOffsets(tps);
            long deadline = System.nanoTime() + 30_000_000_000L;
            while (System.nanoTime() < deadline) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(300))) if (!present.add(Integer.parseInt(r.value()))) dups[0]++;
                boolean done = true;
                for (TopicPartition tp : tps) if (c.position(tp) < endOff.get(tp)) done = false;
                if (done) break;
            }
            System.out.printf("主题末尾偏移量 %s，读到 %d 个不同序号，重复写入 %d 条%n", endOff.values(), present.size(), dups[0]);
        }
        long lost = acked.stream().filter(x -> !present.contains(x)).count();
        long extra = present.stream().filter(x -> !acked.contains(x)).count();
        System.out.printf("已确认 %d 条，其中不在主题里（丢失）%d 条；没被确认却在主题里 %d 条%n", acked.size(), lost, extra);
        if (lost > 0) {
            List<Integer> l = acked.stream().filter(x -> !present.contains(x)).sorted().toList();
            System.out.printf("丢失的序号范围：%d ～ %d%n", l.get(0), l.get(l.size() - 1));
        }
    }
}
