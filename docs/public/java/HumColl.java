import java.util.*;

/** 专题 3：集合底层的数组什么时候变成 G1 的大对象。用法：java HumColl <map|list> <元素个数>，配合 -Xlog:gc* 看 Humongous regions */
public class HumColl {
    static Object keep;

    public static void main(String[] a) {
        String mode = a[0];
        int n = Integer.parseInt(a[1]);
        if (mode.equals("map")) {
            Map<Integer, Integer> m = new HashMap<>();
            for (int i = 0; i < n; i++) m.put(i, i);
            keep = m;
        } else {
            List<Integer> l = new ArrayList<>();
            for (int i = 0; i < n; i++) l.add(i);
            keep = l;
        }
        System.gc();
        System.out.print((mode.equals("map") ? "HashMap 放 " : "ArrayList 放 ") + n + " 个元素 ");
    }
}
