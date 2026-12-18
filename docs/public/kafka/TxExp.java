import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.*;

import java.time.Duration;
import java.util.*;

/**
 * 专题 12 实验：事务。
 *   java TxExp basic 主题          提交 5 条、中止 5 条、再提交 5 条；分别用两种隔离级别读，并看末尾偏移量
 *   java TxExp hang 主题           一个事务写入后既不提交也不中止；另一个普通生产者继续写；观察两种隔离级别能读到多少
 *   java TxExp fence 主题          两个实例用同一个 transactional.id：旧实例被隔离（fenced）
 *   java TxExp pipe tx|plain 输入主题 输出主题 崩溃于第N条(0=不崩溃)
 *       读 → 处理 → 写：输出 value = 输入 value；tx 用事务把"写输出 + 提交输入位移"绑在一起，
 *       plain 先写输出、flush，再提交位移；处理到第 N 条时直接 halt，模拟进程崩溃
 *   java TxExp count 主题          用 read_committed 读完整个主题，统计不同 value 数与重复条数
 */
public class TxExp {
    static final String BS = "localhost:9201,localhost:9202,localhost:9203";
    static final long T0 = System.nanoTime();
    static double now() { return (System.nanoTime() - T0) / 1e9; }

    static KafkaProducer<String, String> producer(String txId, String... kv) {
        Properties p = new Properties();
        p.put("bootstrap.servers", BS);
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        if (txId != null) p.put("transactional.id", txId);
        for (int i = 0; i + 1 < kv.length; i += 2) p.put(kv[i], kv[i + 1]);
        return new KafkaProducer<>(p);
    }
    static KafkaConsumer<String, String> consumer(String iso, String group) {
        Properties p = new Properties();
        p.put("bootstrap.servers", BS);
        p.put("key.deserializer", StringDeserializer.class.getName());
        p.put("value.deserializer", StringDeserializer.class.getName());
        p.put("isolation.level", iso);
        p.put("enable.auto.commit", "false");
        p.put("auto.offset.reset", "earliest");
        if (group != null) p.put("group.id", group);
        return new KafkaConsumer<>(p);
    }
    /** 从头读到"末尾"（对 read_committed 来说是 LSO），返回读到的 value 列表 */
    static List<String> readAll(String topic, String iso, int waitMs) {
        List<String> out = new ArrayList<>();
        try (KafkaConsumer<String, String> c = consumer(iso, null)) {
            TopicPartition tp = new TopicPartition(topic, 0);
            c.assign(List.of(tp)); c.seekToBeginning(List.of(tp));
            long end = System.nanoTime() + waitMs * 1_000_000L;
            while (System.nanoTime() < end) for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(200))) out.add(r.value());
        }
        return out;
    }
    static long endOffset(String topic, String iso) {
        try (KafkaConsumer<String, String> c = consumer(iso, null)) {
            TopicPartition tp = new TopicPartition(topic, 0);
            return c.endOffsets(List.of(tp)).get(tp);
        }
    }

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "basic" -> basic(a[1]);
            case "hang" -> hang(a[1]);
            case "fence" -> fence(a[1]);
            case "pipe" -> pipe(a[1].equals("tx"), a[2], a[3], Integer.parseInt(a[4]));
            case "count" -> count(a[1]);
        }
    }

    static void basic(String topic) {
        try (KafkaProducer<String, String> p = producer("tx-basic-" + topic)) {
            p.initTransactions();
            String[][] plan = {{"commit", "a"}, {"abort", "b"}, {"commit", "c"}};
            for (String[] step : plan) {
                p.beginTransaction();
                for (int i = 1; i <= 5; i++) p.send(new ProducerRecord<>(topic, "m1", step[1] + i));
                p.flush();
                if (step[0].equals("commit")) p.commitTransaction(); else p.abortTransaction();
            }
        }
        System.out.println("read_uncommitted 读到：" + readAll(topic, "read_uncommitted", 3000));
        System.out.println("read_committed   读到：" + readAll(topic, "read_committed", 3000));
        System.out.println("末尾偏移量（read_uncommitted 看到的高水位）：" + endOffset(topic, "read_uncommitted"));
    }

    static void hang(String topic) throws Exception {
        KafkaProducer<String, String> tx = producer("tx-hang-" + topic, "transaction.timeout.ms", "15000");
        tx.initTransactions();
        tx.beginTransaction();
        for (int i = 1; i <= 5; i++) tx.send(new ProducerRecord<>(topic, "m1", "tx" + i));
        tx.flush();
        System.out.printf("%5.1fs 事务写入 5 条，不提交、不中止（transaction.timeout.ms=15000）%n", now());
        try (KafkaProducer<String, String> p = producer(null)) {
            for (int i = 1; i <= 10; i++) p.send(new ProducerRecord<>(topic, "m2", "plain" + i)).get();
        }
        System.out.printf("%5.1fs 普通生产者又写入 10 条%n", now());
        for (int k = 0; k < 6; k++) {
            System.out.printf("%5.1fs 高水位 %d，read_committed 末尾（LSO）%d；read_committed 能读到 %d 条%n",
                    now(), endOffset(topic, "read_uncommitted"), endOffset(topic, "read_committed"),
                    readAll(topic, "read_committed", 1500).size());
            Thread.sleep(3500);
        }
        try { tx.commitTransaction(); System.out.println("挂起的事务居然提交成功了"); }
        catch (Exception e) { System.out.printf("%5.1fs 超时后再提交：%s%n", now(), e.getClass().getSimpleName()); }
        tx.close(Duration.ZERO);
        System.out.println("read_committed 最终读到：" + readAll(topic, "read_committed", 2000));
    }

    static void fence(String topic) throws Exception {
        KafkaProducer<String, String> a = producer("tx-meter-writer");
        a.initTransactions();
        a.beginTransaction();
        a.send(new ProducerRecord<>(topic, "m1", "fromA")).get();
        System.out.printf("%5.1fs 实例 A 开启事务并写入 1 条%n", now());
        KafkaProducer<String, String> b = producer("tx-meter-writer");
        b.initTransactions();
        System.out.printf("%5.1fs 实例 B 用同一个 transactional.id 初始化（A 未提交的事务被中止）%n", now());
        try { a.send(new ProducerRecord<>(topic, "m1", "fromA-2")).get(); a.commitTransaction(); System.out.println("A 提交成功（不应发生）"); }
        catch (Exception e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            System.out.printf("%5.1fs 实例 A 再写入或提交：%s%n", now(), c.getClass().getSimpleName());
        }
        a.close(Duration.ZERO);
        b.beginTransaction(); b.send(new ProducerRecord<>(topic, "m1", "fromB")); b.commitTransaction(); b.close();
        System.out.println("read_committed 读到：" + readAll(topic, "read_committed", 2000));
    }

    static void pipe(boolean tx, String in, String out, int crashAt) throws Exception {
        String group = "pipe-" + out;
        KafkaProducer<String, String> p = tx ? producer("tx-" + out) : producer(null);
        if (tx) p.initTransactions();
        int processed = 0;
        try (KafkaConsumer<String, String> c = consumer("read_committed", group)) {
            c.subscribe(List.of(in));
            int idle = 0; boolean got = false; long start = System.nanoTime();
            while (got ? idle < 10 : System.nanoTime() - start < 70_000_000_000L) {   // 加入组要几秒，崩溃的旧成员要等会话超时（45 秒）才离组；读到数据后连续 3 秒没新数据就结束
                ConsumerRecords<String, String> rs = c.poll(Duration.ofMillis(300));
                if (rs.isEmpty()) { idle++; continue; }
                got = true;
                idle = 0;
                if (tx) p.beginTransaction();
                Map<TopicPartition, OffsetAndMetadata> offs = new HashMap<>();
                for (ConsumerRecord<String, String> r : rs) {
                    p.send(new ProducerRecord<>(out, r.key(), r.value()));
                    offs.put(new TopicPartition(r.topic(), r.partition()), new OffsetAndMetadata(r.offset() + 1));
                    if (++processed == crashAt) {
                        p.flush();   // 输出已经写进 broker，但位移还没提交（tx 模式下事务也还没提交）
                        System.out.printf("处理到第 %d 条时进程崩溃（输出已写出，尚未提交）%n", processed);
                        Runtime.getRuntime().halt(1);
                    }
                }
                if (tx) { p.sendOffsetsToTransaction(offs, c.groupMetadata()); p.commitTransaction(); }
                else { p.flush(); c.commitSync(offs); }
            }
        }
        p.close();
        System.out.printf("本次处理 %d 条后输入读完%n", processed);
    }

    static void count(String topic) {
        List<String> v = readAll(topic, "read_committed", 4000);
        Set<String> s = new HashSet<>(v);
        System.out.printf("%s：read_committed 读到 %d 条，不同 value %d 个，重复 %d 条%n", topic, v.size(), s.size(), v.size() - s.size());
    }
}
