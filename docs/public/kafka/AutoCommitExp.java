import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.serialization.StringDeserializer;

import java.io.FileOutputStream;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * 专题 6 实验：自动提交下，消费者"处理到一半被 kill -9"时会重复还是会丢。
 * 每处理完一条，就把记录的序号写进结果文件（不经缓冲，进程被杀也不会丢已写的行）。
 * 用法：java AutoCommitExp 主题 组名 结果文件 模式(sync|async) 每条处理毫秒 [key=value ...]
 *   sync ：在 poll 循环里逐条处理完再 poll（最常见的写法）
 *   async：把记录交给另一个线程处理，poll 循环立刻继续（"提速"的常见写法）
 */
public class AutoCommitExp {
    public static void main(String[] a) throws Exception {
        String topic = a[0], group = a[1], out = a[2], mode = a[3];
        int workMs = Integer.parseInt(a[4]);
        Properties p = new Properties();
        p.put("bootstrap.servers", "localhost:9092");
        p.put("group.id", group);
        p.put("key.deserializer", StringDeserializer.class.getName());
        p.put("value.deserializer", StringDeserializer.class.getName());
        p.put("auto.offset.reset", "earliest");
        for (int i = 5; i < a.length; i++) {
            String[] kv = a[i].split("=", 2);
            p.put(kv[0], kv[1]);
        }
        FileOutputStream fo = new FileOutputStream(out, true);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(p)) {
            c.subscribe(List.of(topic));
            while (true) {
                ConsumerRecords<String, String> rs = c.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> r : rs) {
                    Runnable job = () -> {
                        try { Thread.sleep(workMs); } catch (InterruptedException e) { }
                        try { fo.write((r.value() + "\n").getBytes()); } catch (Exception e) { }
                    };
                    if (mode.equals("async")) worker.submit(job); else job.run();
                }
            }
        }
    }
}
