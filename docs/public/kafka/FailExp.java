import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.RecordDeserializationException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.*;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;

/**
 * 专题 10 实验：消费者组下的失败处理。读数是虚构电表 m0..m4 的累计值（value = 序号），
 * "处理" = 用本条累计值减去这块表上一条的累计值得到增量；增量为负说明处理顺序乱了。
 * 用法：java FailExp 模式 主题前缀
 *   retrytopic ：序号 10 第一次处理失败，转发到重试主题（延迟 2 秒后重试），主流程继续
 *   blocking   ：序号 10 前 3 次处理失败，原地重试（每次间隔 1 秒），第 4 次成功
 *   poison     ：主题里混入一条无法反序列化的记录
 *   outage-dlq ：第 3～13 秒数据库不可用；每条失败重试 3 次（间隔 100 ms）后转死信，继续下一条
 *   outage-pause：同样的停摆；第一次失败就暂停分区、退回这一条，每秒探测一次，恢复后继续
 */
public class FailExp {
    static final long T0 = System.nanoTime();
    static double now() { return (System.nanoTime() - T0) / 1e9; }
    static final String BS = "localhost:9201,localhost:9202,localhost:9203";

    static Properties cprops(String group) {
        Properties p = new Properties();
        p.put("bootstrap.servers", BS);
        p.put("group.id", group);
        p.put("auto.offset.reset", "earliest");
        p.put("enable.auto.commit", "false");
        p.put("key.deserializer", StringDeserializer.class.getName());
        p.put("value.deserializer", StringDeserializer.class.getName());
        return p;
    }
    static KafkaProducer<String, String> producer() {
        Properties p = new Properties();
        p.put("bootstrap.servers", BS);
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        return new KafkaProducer<>(p);
    }

    // 处理结果：每块表上一条的累计值、处理顺序记录
    static final Map<String, Integer> lastSeq = new HashMap<>();
    static final List<String> order = Collections.synchronizedList(new ArrayList<>());
    static int negatives = 0;
    static synchronized void apply(String key, int seq, String via) {
        Integer prev = lastSeq.get(key);
        int delta = prev == null ? 0 : seq - prev;
        if (delta < 0) negatives++;
        lastSeq.put(key, seq);
        order.add(String.format("%.2fs %s#%d%s%s", now(), key, seq, via, delta < 0 ? "（增量为负）" : ""));
    }

    public static void main(String[] a) throws Exception {
        String mode = a[0], pre = a[1];
        switch (mode) {
            case "retrytopic" -> retryTopic(pre);
            case "blocking" -> blocking(pre);
            case "poison" -> poison(pre);
            default -> outage(pre, mode.equals("outage-pause"));
        }
    }

    static void fill(String topic, int n, int meters) throws Exception {
        try (KafkaProducer<String, String> p = producer()) {
            for (int i = 0; i < n; i++) p.send(new ProducerRecord<>(topic, "m" + (i % meters), String.valueOf(i))).get();
        }
    }

    // ---------- 非阻塞重试：重试主题 ----------
    static void retryTopic(String pre) throws Exception {
        String main = pre, retry = pre + "-retry";
        fill(main, 30, 1);
        AtomicBoolean stop = new AtomicBoolean();
        Thread rt = new Thread(() -> {
            try (KafkaConsumer<String, String> c = new KafkaConsumer<>(cprops("g-" + retry))) {
                c.subscribe(List.of(retry));
                while (!stop.get()) {
                    for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(100))) {
                        long due = ByteBuffer.wrap(r.headers().lastHeader("due").value()).getLong();
                        long wait = due - System.currentTimeMillis();
                        if (wait > 0) try { Thread.sleep(wait); } catch (InterruptedException e) { }  // 简化：到期前不处理（真实实现是暂停分区）
                        apply(r.key(), Integer.parseInt(r.value()), " ←来自重试主题");
                        c.commitSync();
                    }
                }
            }
        });
        rt.start();
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(cprops("g-" + main)); KafkaProducer<String, String> p = producer()) {
            c.subscribe(List.of(main));
            int seen = 0;
            while (seen < 30) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(100))) {
                    seen++;
                    int seq = Integer.parseInt(r.value());
                    if (seq == 10) {  // 处理失败：转发到重试主题，2 秒后到期
                        ProducerRecord<String, String> pr = new ProducerRecord<>(retry, r.key(), r.value());
                        pr.headers().add("due", ByteBuffer.allocate(8).putLong(System.currentTimeMillis() + 2000).array());
                        p.send(pr).get();
                        order.add(String.format("%.2fs %s#%d 处理失败，转发到重试主题", now(), r.key(), seq));
                    } else {
                        Thread.sleep(50);
                        apply(r.key(), seq, "");
                    }
                }
                c.commitSync();
            }
        }
        Thread.sleep(4000);
        stop.set(true);
        rt.join();
        order.forEach(System.out::println);
        System.out.println("增量为负的次数：" + negatives);
    }

    // ---------- 阻塞重试：原地重试 ----------
    static void blocking(String pre) throws Exception {
        fill(pre, 30, 1);
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(cprops("g-" + pre))) {
            c.subscribe(List.of(pre));
            int seen = 0;
            while (seen < 30) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(100))) {
                    seen++;
                    int seq = Integer.parseInt(r.value());
                    for (int attempt = 1; ; attempt++) {
                        if (seq == 10 && attempt <= 3) {
                            order.add(String.format("%.2fs %s#%d 第 %d 次处理失败，1 秒后原地重试", now(), r.key(), seq, attempt));
                            Thread.sleep(1000);
                            continue;
                        }
                        Thread.sleep(50);
                        apply(r.key(), seq, attempt > 1 ? "（第 " + attempt + " 次成功）" : "");
                        break;
                    }
                }
                c.commitSync();
            }
        }
        order.stream().filter(s -> s.matches(".*#(8|9|10|11|12)\\D.*")).forEach(System.out::println);
        System.out.println("增量为负的次数：" + negatives);
    }

    // ---------- 毒消息 ----------
    static void poison(String pre) throws Exception {
        // 写 5 条 4 字节整数、1 条 3 字节的坏数据、再 5 条整数
        Properties pp = new Properties();
        pp.put("bootstrap.servers", BS);
        pp.put("key.serializer", StringSerializer.class.getName());
        pp.put("value.serializer", ByteArraySerializer.class.getName());
        try (KafkaProducer<String, byte[]> p = new KafkaProducer<>(pp)) {
            for (int i = 0; i < 11; i++) {
                byte[] v = i == 5 ? "bad".getBytes(StandardCharsets.UTF_8) : ByteBuffer.allocate(4).putInt(1000 + i).array();
                p.send(new ProducerRecord<>(pre, "m1", v)).get();
            }
        }
        Properties cp = cprops("g-" + pre);
        cp.put("value.deserializer", IntegerDeserializer.class.getName());
        try (KafkaConsumer<String, Integer> c = new KafkaConsumer<>(cp)) {
            c.subscribe(List.of(pre));
            int got = 0, errors = 0;
            long until = System.nanoTime() + 20_000_000_000L;
            boolean handle = false;
            while (got < 10 && System.nanoTime() < until) {
                try {
                    for (ConsumerRecord<String, Integer> r : c.poll(Duration.ofMillis(200))) {
                        got++;
                        System.out.printf("%.2fs 读到偏移量 %d：%d%n", now(), r.offset(), r.value());
                    }
                    c.commitSync();
                } catch (RecordDeserializationException e) {
                    errors++;
                    if (errors <= 3) System.out.printf("%.2fs 第 %d 次 poll 抛出 %s：分区 %s 偏移量 %d%n", now(), errors, e.getClass().getSimpleName(), e.topicPartition(), e.offset());
                    if (errors == 5) {
                        System.out.printf("%.2fs 连续 %d 次卡在同一个偏移量；现在改为跳过它（seek 到 %d），原始字节可转存死信%n", now(), errors, e.offset() + 1);
                        handle = true;
                    }
                    if (handle) c.seek(e.topicPartition(), e.offset() + 1);
                }
            }
            System.out.printf("共读到 %d 条正常记录，反序列化异常 %d 次%n", got, errors);
        }
    }

    // ---------- 依赖停摆：转死信 vs 暂停 ----------
    static boolean dbUp() { double t = now(); return t < 3 || t > 13; }

    static void outage(String pre, boolean pauseMode) throws Exception {
        String dlq = pre + "-dlt";
        AtomicBoolean producing = new AtomicBoolean(true);
        Map<String, Long> sentAt = Collections.synchronizedMap(new HashMap<>());
        Thread prod = new Thread(() -> {
            try (KafkaProducer<String, String> p = producer()) {
                for (int i = 0; i < 1000; i++) {          // 20 秒，每秒 50 条，5 块表
                    sentAt.put(String.valueOf(i), System.nanoTime());
                    p.send(new ProducerRecord<>(pre, "m" + (i % 5), String.valueOf(i)));
                    Thread.sleep(20);
                }
            } catch (Exception e) { }
            producing.set(false);
        });
        prod.start();
        int ok = 0, dead = 0;
        double maxDelay = 0;
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(cprops("g-" + pre)); KafkaProducer<String, String> p = producer()) {
            c.subscribe(List.of(pre));
            while (ok + dead < 1000 && now() < 60) {
                ConsumerRecords<String, String> rs = c.poll(Duration.ofMillis(100));
                outer:
                for (TopicPartition tp : rs.partitions()) {
                    for (ConsumerRecord<String, String> r : rs.records(tp)) {
                        if (pauseMode) {
                            if (!dbUp()) {
                                // 依赖不可用：退回到这一条，暂停分区；之后每秒探测一次
                                c.seek(tp, r.offset());
                                c.pause(c.assignment());
                                System.out.printf("%.2fs 数据库不可用：暂停消费，停在偏移量 %d%n", now(), r.offset());
                                while (!dbUp()) { c.poll(Duration.ofMillis(1000)); }
                                c.resume(c.paused());
                                System.out.printf("%.2fs 数据库恢复：继续消费%n", now());
                                break outer;
                            }
                        } else {
                            boolean done = false;
                            for (int i = 0; i < 3 && !done; i++) {
                                if (dbUp()) done = true; else Thread.sleep(100);
                            }
                            if (!done) {
                                p.send(new ProducerRecord<>(dlq, r.key(), r.value())).get();   // 死信写入确认后再提交位移
                                dead++;
                                c.commitSync(Map.of(tp, new OffsetAndMetadata(r.offset() + 1)));
                                continue;
                            }
                        }
                        Thread.sleep(2);
                        ok++;
                        Long s = sentAt.get(r.value());
                        if (s != null) maxDelay = Math.max(maxDelay, (System.nanoTime() - s) / 1e9);
                        c.commitSync(Map.of(tp, new OffsetAndMetadata(r.offset() + 1)));
                    }
                }
            }
        }
        prod.join();
        System.out.printf("%s：正常处理 %d 条，转入死信 %d 条，从写入到处理完的最长延迟 %.1f 秒%n",
                pauseMode ? "暂停消费" : "重试 3 次后转死信", ok, dead, maxDelay);
    }
}
