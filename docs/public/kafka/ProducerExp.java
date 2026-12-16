import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.Metric;
import org.apache.kafka.common.MetricName;
import org.apache.kafka.common.serialization.StringSerializer;

import java.util.*;
import java.util.concurrent.atomic.*;

/**
 * 专题 4 实验用生产者：发送虚构的电表读数，统计吞吐、端到端确认延迟和生产者内部指标。
 * 用法：java -cp "$K/libs/*" ProducerExp.java 主题 条数 电表数(0=不带key) 速率(条/秒,-1=不限) [key=value ...]
 */
public class ProducerExp {
    public static void main(String[] a) throws Exception {
        String topic = a[0];
        int n = Integer.parseInt(a[1]);
        int meters = Integer.parseInt(a[2]);
        int rate = Integer.parseInt(a[3]);
        Properties p = new Properties();
        p.put("bootstrap.servers", "localhost:9092");
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        for (int i = 4; i < a.length; i++) {
            String[] kv = a[i].split("=", 2);
            p.put(kv[0], kv[1]);
        }
        long[] lat = new long[n];
        AtomicInteger done = new AtomicInteger();
        AtomicInteger err = new AtomicInteger();
        Map<String, Integer> errs = new java.util.concurrent.ConcurrentHashMap<>();
        long maxBlock = 0;
        Random r = new Random(42);
        try (KafkaProducer<String, String> pr = new KafkaProducer<>(p)) {
            long start = System.nanoTime();
            for (int i = 0; i < n; i++) {
                if (rate > 0) {
                    long due = start + (long) i * 1_000_000_000L / rate;
                    while (System.nanoTime() < due) Thread.onSpinWait();
                }
                String m = "m" + (meters > 0 ? i % meters : r.nextInt(1000));
                String v = String.format("{\"meter\":\"%s\",\"ts\":\"2026-12-01T%02d:%02d:00Z\",\"energy_kwh\":%.1f,\"voltage\":%.1f,\"status\":\"ok\"}",
                        m, (i / 4000) % 24, (i / 1000) % 4 * 15, 1000 + i * 0.1, 220 + r.nextGaussian());
                final int idx = i;
                final long t0 = System.nanoTime();
                ProducerRecord<String, String> rec = meters > 0 ? new ProducerRecord<>(topic, m, v) : new ProducerRecord<>(topic, v);
                pr.send(rec, (md, ex) -> {
                    lat[idx] = System.nanoTime() - t0;
                    if (ex != null) { if (err.getAndIncrement() == 0) System.out.println("首个失败：" + ex); errs.merge(ex.getClass().getSimpleName(), 1, Integer::sum); }
                    done.incrementAndGet();
                });
                long blocked = System.nanoTime() - t0;
                if (blocked > maxBlock) maxBlock = blocked;
            }
            pr.flush();
            long el = System.nanoTime() - start;
            long[] s = Arrays.copyOf(lat, n);
            Arrays.sort(s);
            double avg = Arrays.stream(s).average().orElse(0) / 1e6;
            Map<String, Double> mm = new TreeMap<>();
            for (Map.Entry<MetricName, ? extends Metric> e : pr.metrics().entrySet()) {
                MetricName k = e.getKey();
                if (!k.group().equals("producer-metrics")) continue;
                Object val = e.getValue().metricValue();
                if (val instanceof Double d) mm.put(k.name(), d);
            }
            System.out.printf("吞吐=%.0f 条/秒  确认延迟 平均=%.2fms p50=%.2fms p99=%.2fms  send()最长阻塞=%.1fms  失败=%d%n",
                    n / (el / 1e9), avg, s[n / 2] / 1e6, s[(int) (n * 0.99)] / 1e6, maxBlock / 1e6, err.get());
            System.out.printf("批平均字节=%.0f  每请求记录数=%.1f  压缩率=%.3f  累加器排队平均=%.2fms  请求延迟平均=%.2fms  缓冲区等待总计=%.0fms  发出字节=%.0f%n",
                    mm.get("batch-size-avg"), mm.get("records-per-request-avg"), mm.get("compression-rate-avg"),
                    mm.get("record-queue-time-avg"), mm.get("request-latency-avg"),
                    mm.getOrDefault("bufferpool-wait-time-ns-total", 0.0) / 1e6, mm.get("outgoing-byte-total"));
            if (!errs.isEmpty()) System.out.println("失败按类型：" + errs);
        }
    }
}
