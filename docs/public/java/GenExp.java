// 专题 2 实验：模拟入库服务处理一批批读数（数据全部虚构），观察“活下来的对象”与停顿的关系
// 每批：解析出 batch 条读数（临时对象）→ 逐条与该表的上一条读数比较算增量 → 更新“每块表最近一条读数”
// -Dretain=N：处理完的批不马上丢，多留 N 批（模拟对象在处理链路上多停留一会儿）
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

public class GenExp {
    static final class Reading {
        final String meter; final long ts; final double kwh;
        Reading(String meter, long ts, double kwh) { this.meter = meter; this.ts = ts; this.kwh = kwh; }
    }
    public static void main(String[] args) {
        int meters = Integer.getInteger("meters", 100_000), batch = Integer.getInteger("batch", 5_000);
        int retain = Integer.getInteger("retain", 0), seconds = Integer.getInteger("seconds", 20);
        Map<String, Reading> latest = new HashMap<>();              // 长期存活：每块表最近一条读数
        ArrayDeque<Reading[]> recent = new ArrayDeque<>();          // 中等寿命：最近 retain 批
        long batches = 0, seq = 0; double sumDelta = 0;
        long end = System.nanoTime() + seconds * 1_000_000_000L;
        while (System.nanoTime() < end) {
            Reading[] b = new Reading[batch];
            for (int i = 0; i < batch; i++, seq++) {
                int m = (int) (seq % meters);
                b[i] = new Reading("m" + (1_000_000 + m), 1_800_000_000_000L + seq, 1000.0 + seq * 0.25);   // “解析”：每条一个新对象、一个新字符串
            }
            for (Reading r : b) {
                Reading prev = latest.put(r.meter, r);
                if (prev != null) sumDelta += r.kwh - prev.kwh;
            }
            if (retain > 0) { recent.addLast(b); if (recent.size() > retain) recent.removeFirst(); }
            batches++;
        }
        System.out.printf("retain=%d：%d 秒处理 %d 批（每秒 %.0f 万条），增量合计 %.1f%n",
            retain, seconds, batches, batches * (double) batch / seconds / 1e4, sumDelta);
    }
}
