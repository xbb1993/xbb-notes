import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 专题 7 实验：组里先有 A、B 两个消费者，第 joinAt 秒加入 C，看每个分区停了多久、谁的分区被收回。
 * 用法：java RebalanceExp 主题 组名 总秒数 joinAt [key=value ...]
 * 例：partition.assignment.strategy=org.apache.kafka.clients.consumer.RangeAssignor（急切）
 *     partition.assignment.strategy=org.apache.kafka.clients.consumer.CooperativeStickyAssignor（协作）
 *     group.protocol=consumer（KIP-848 新协议）
 */
public class RebalanceExp {
    static final long T0 = System.nanoTime();
    static final int WORK = Integer.getInteger("work", 0);  // 每条记录的处理毫秒数
    static double now() { return (System.nanoTime() - T0) / 1e9; }
    static final Map<Integer, List<Double>> seen = new ConcurrentHashMap<>();
    static final List<String> events = Collections.synchronizedList(new ArrayList<>());

    public static void main(String[] a) throws Exception {
        String topic = a[0], group = a[1];
        int total = Integer.parseInt(a[2]), joinAt = Integer.parseInt(a[3]);
        Properties base = new Properties();
        base.put("bootstrap.servers", "localhost:9092");
        base.put("group.id", group);
        base.put("key.deserializer", StringDeserializer.class.getName());
        base.put("value.deserializer", StringDeserializer.class.getName());
        base.put("auto.offset.reset", "latest");
        for (int i = 4; i < a.length; i++) {
            String[] kv = a[i].split("=", 2);
            base.put(kv[0], kv[1]);
        }
        AtomicBoolean stop = new AtomicBoolean();
        List<Thread> ts = new ArrayList<>();
        ts.add(start("A", topic, base, stop));
        ts.add(start("B", topic, base, stop));
        Thread.sleep(joinAt * 1000L);
        events.add(String.format("%6.2fs  C 启动", now()));
        ts.add(start("C", topic, base, stop));
        Thread.sleep((total - joinAt) * 1000L);
        stop.set(true);
        for (Thread t : ts) t.join();
        events.forEach(System.out::println);
        System.out.println("C 加入后各分区最长的处理间隔（秒）：");
        double worst = 0;
        for (int p : new TreeSet<>(seen.keySet())) {
            List<Double> l = new ArrayList<>(seen.get(p));
            Collections.sort(l);
            double g = 0, b = 0;
            for (int i = 1; i < l.size(); i++) {
                double d = l.get(i) - l.get(i - 1);
                if (l.get(i) > joinAt) g = Math.max(g, d);
                else if (l.get(i - 1) > joinAt - 6) b = Math.max(b, d);
            }
            worst = Math.max(worst, g);
            System.out.printf("  分区 %d：%.2f（加入前 6 秒内的最长间隔 %.2f）%n", p, g, b);
        }
        System.out.printf("最长 %.2f 秒%n", worst);
    }

    static Thread start(String name, String topic, Properties base, AtomicBoolean stop) {
        Thread t = new Thread(() -> {
            Properties p = new Properties();
            p.putAll(base);
            p.put("client.id", name);
            try (KafkaConsumer<String, String> c = new KafkaConsumer<>(p)) {
                c.subscribe(List.of(topic), new ConsumerRebalanceListener() {
                    public void onPartitionsRevoked(Collection<TopicPartition> ps) {
                        if (!ps.isEmpty()) events.add(String.format("%6.2fs  %s 被收回 %s", now(), name, ids(ps)));
                    }
                    public void onPartitionsAssigned(Collection<TopicPartition> ps) {
                        events.add(String.format("%6.2fs  %s 新分到 %s（当前持有 %s）", now(), name, ids(ps), ids(c.assignment())));
                    }
                    public void onPartitionsLost(Collection<TopicPartition> ps) {
                        events.add(String.format("%6.2fs  %s 丢失 %s", now(), name, ids(ps)));
                    }
                });
                while (!stop.get()) {
                    for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(100))) {
                        if (WORK > 0) try { Thread.sleep(WORK); } catch (InterruptedException e) { }
                        seen.computeIfAbsent(r.partition(), k -> Collections.synchronizedList(new ArrayList<>())).add(now());
                    }
                }
            }
        });
        t.start();
        return t;
    }

    static String ids(Collection<TopicPartition> ps) {
        List<Integer> l = new ArrayList<>();
        for (TopicPartition tp : ps) l.add(tp.partition());
        Collections.sort(l);
        return l.toString();
    }
}
