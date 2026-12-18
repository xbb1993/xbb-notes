import org.apache.kafka.clients.producer.internals.BuiltInPartitioner;
import java.nio.charset.StandardCharsets;

/** 专题 8：用生产者内置的按 key 分区函数，计算分区数从 from 变成 to 时，有多少比例的 key 换了分区。 */
public class KeyMoveExp {
    public static void main(String[] a) {
        int keys = Integer.parseInt(a[0]);
        for (int i = 1; i < a.length; i++) {
            String[] ft = a[i].split("->");
            int from = Integer.parseInt(ft[0]), to = Integer.parseInt(ft[1]);
            int moved = 0;
            int[] cnt = new int[to];
            for (int k = 0; k < keys; k++) {
                byte[] b = ("m" + k).getBytes(StandardCharsets.UTF_8);
                int p1 = BuiltInPartitioner.partitionForKey(b, from), p2 = BuiltInPartitioner.partitionForKey(b, to);
                if (p1 != p2) moved++;
                cnt[p2]++;
            }
            int mn = Integer.MAX_VALUE, mx = 0;
            for (int c : cnt) { mn = Math.min(mn, c); mx = Math.max(mx, c); }
            System.out.printf("%d → %d 个分区：%d 个 key 中 %d 个换了分区（%.1f%%）；之后每分区 key 数 最少 %d、最多 %d%n",
                    from, to, keys, moved, 100.0 * moved / keys, mn, mx);
        }
        for (String k : new String[]{"m1", "m2", "m3", "m4"})
            System.out.printf("%s：6 个分区时进分区 %d，8 个分区时进分区 %d%n", k,
                    BuiltInPartitioner.partitionForKey(k.getBytes(StandardCharsets.UTF_8), 6),
                    BuiltInPartitioner.partitionForKey(k.getBytes(StandardCharsets.UTF_8), 8));
    }
}
