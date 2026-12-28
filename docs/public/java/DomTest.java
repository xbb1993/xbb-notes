import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

/** HprofDom 的自测：造一个结构已知的堆，转储出来，看算出的独占大小对不对。用法：java -Xmx512m DomTest out.hprof */
public class DomTest {
    static Object[] holderA;       // 独占 100 个 1 MB 的数组
    static List<byte[]> holderB;   // 独占 50 个 1 MB 的数组
    static byte[] shared;          // 20 MB，同时被上面两个容器引用，所以不归其中任何一个独占

    public static void main(String[] a) throws Exception {
        shared = new byte[20 << 20];
        holderA = new Object[101];
        for (int i = 0; i < 100; i++) holderA[i] = new byte[1 << 20];
        holderA[100] = shared;
        holderB = new ArrayList<>();
        for (int i = 0; i < 50; i++) holderB.add(new byte[1 << 20]);
        holderB.add(shared);
        var bean = ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class);
        bean.dumpHeap(a[0], true);
        System.out.println("已转储到 " + a[0]);
    }
}
