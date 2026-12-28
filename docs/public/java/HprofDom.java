import java.io.RandomAccessFile;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 专题 5：读一份堆转储（.hprof），算出“谁独占着多少内存”，并给出占得最多的那个对象到 GC Roots 的引用链。
 * 做的事和堆分析工具里的“支配树”视图一样，只是很简陋：
 *   1) 把转储里的对象和引用读成一张图；
 *   2) 算出每个对象的直接支配者（从根出发，到这个对象的每一条路都要经过的最近的那个对象）；
 *   3) 一个对象的“独占大小”= 它自己 + 所有被它支配的对象；
 *   4) 从占得最多的顶层对象开始，每一层挑最大的孩子往下走，直到内存分散开；
 *   5) 给出到达那里的最短引用链（不走弱引用、软引用）。
 * 对象自身的大小按专题 1 的规则估算（对象头 12 字节、引用 4 字节、按 8 字节对齐）；堆大于 32 GB 时加 -Dref=8。
 * 用法：java -Xmx3g HprofDom dump.hprof [列出前几个，默认 8]
 * 只是为了看懂原理：真正排查问题请用 MAT 之类的工具。
 */
public class HprofDom {
    static final int HDR = 12, ARR_HDR = 16;
    static final int REF = Integer.getInteger("ref", 4);

    // ---- 文件访问：按 1 GB 一段映射 ----
    static MappedByteBuffer[] maps;
    static long fileSize;
    static int idSize;

    static int u1(long p) { return maps[(int) (p >>> 30)].get((int) (p & 0x3FFFFFFF)) & 0xFF; }
    static long uN(long p, int n) { long v = 0; for (int i = 0; i < n; i++) v = (v << 8) | u1(p + i); return v; }
    static long u4(long p) {
        int off = (int) (p & 0x3FFFFFFF);
        return off <= 0x3FFFFFFC ? maps[(int) (p >>> 30)].getInt(off) & 0xFFFFFFFFL : uN(p, 4);
    }
    static long id(long p) {
        int off = (int) (p & 0x3FFFFFFF);
        if (idSize == 8) return off <= 0x3FFFFFF8 ? maps[(int) (p >>> 30)].getLong(off) : uN(p, 8);
        return u4(p);
    }

    // ---- long -> int 的开放寻址表 ----
    static long[] hKeys; static int[] hVals; static int hMask;
    static void hInit(int n) { int cap = Integer.highestOneBit(Math.max(16, n) * 2 - 1) * 2; hKeys = new long[cap]; hVals = new int[cap]; hMask = cap - 1; }
    static int hSlot(long k) { int h = (int) ((k * 0x9E3779B97F4A7C15L) >>> 32) & hMask; while (hKeys[h] != 0 && hKeys[h] != k) h = (h + 1) & hMask; return h; }
    static void hPut(long k, int v) { int s = hSlot(k); hKeys[s] = k; hVals[s] = v; }
    static int hGet(long k) { if (k == 0) return -1; int s = hSlot(k); return hKeys[s] == k ? hVals[s] : -1; }

    static final class Cls {
        long id, superId, off; String name;
        byte[] fTypes; long[] fNames;          // 本类声明的实例字段
        int[] refOffs; long[] refNames; int[] refWeak; int dataSize, shallow;   // 连同父类算出的结果
        boolean isRef;                          // 是不是 java.lang.ref.Reference 的子类
    }

    static final Map<Long, String> strings = new HashMap<>();
    static final Map<Long, Long> classNameId = new HashMap<>();
    static final Map<Long, Cls> classes = new HashMap<>();
    static long[] nodeId = new long[1 << 20], nodeOff = new long[1 << 20];
    static int n;
    static int[] shallow;
    static final List<long[]> roots = new ArrayList<>();           // {对象 id, 根的类型, 线程序号}
    static final Map<Long, Long> threadObj = new HashMap<>();      // 线程序号 -> 线程对象 id

    static int typeSize(int t) {
        switch (t) { case 2: return idSize; case 4: case 8: return 1; case 5: case 9: return 2; case 6: case 10: return 4; default: return 8; }
    }
    static int align8(long v) { return (int) ((v + 7) & ~7L); }

    static void addNode(long id, long off) {
        if (n == nodeId.length) { nodeId = Arrays.copyOf(nodeId, n * 2); nodeOff = Arrays.copyOf(nodeOff, n * 2); }
        nodeId[n] = id; nodeOff[n] = off; n++;
    }

    /** 跳过一条子记录，返回下一条的位置；pass 1 里顺便登记对象、类和根 */
    static long scan(long p) {
        long start = p; int t = u1(p++);
        switch (t) {
            case 0xFF: case 0x05: case 0x07: roots.add(new long[]{id(p), t, -1}); return p + idSize;
            case 0x01: roots.add(new long[]{id(p), t, -1}); return p + 2L * idSize;
            case 0x02: case 0x03: roots.add(new long[]{id(p), t, u4(p + idSize)}); return p + idSize + 8;
            case 0x04: case 0x06: roots.add(new long[]{id(p), t, u4(p + idSize)}); return p + idSize + 4;
            case 0x08: roots.add(new long[]{id(p), t, u4(p + idSize)}); threadObj.put(u4(p + idSize), id(p)); return p + idSize + 8;
            case 0x20: {
                Cls c = new Cls(); c.id = id(p); c.off = start; c.superId = id(p + idSize + 4);
                p += 7L * idSize + 8;
                int cp = (int) uN(p, 2); p += 2;
                for (int i = 0; i < cp; i++) { int ty = u1(p + 2); p += 3 + typeSize(ty); }
                int st = (int) uN(p, 2); p += 2;
                for (int i = 0; i < st; i++) { int ty = u1(p + idSize); p += idSize + 1 + typeSize(ty); }
                int fn = (int) uN(p, 2); p += 2;
                c.fTypes = new byte[fn]; c.fNames = new long[fn];
                for (int i = 0; i < fn; i++) { c.fNames[i] = id(p); c.fTypes[i] = (byte) u1(p + idSize); p += idSize + 1; }
                classes.put(c.id, c); addNode(c.id, start); return p;
            }
            case 0x21: addNode(id(p), start); return p + 2L * idSize + 8 + u4(p + 2L * idSize + 4);
            case 0x22: addNode(id(p), start); return p + 2L * idSize + 8 + u4(p + idSize + 4) * idSize;
            case 0x23: addNode(id(p), start); return p + idSize + 9 + u4(p + idSize + 4) * typeSize(u1(p + idSize + 8));
            default: throw new IllegalStateException("不认识的子记录类型 0x" + Integer.toHexString(t) + "，位置 " + start);
        }
    }

    static void layout(Cls c) {
        if (c.refOffs != null) return;
        List<Integer> offs = new ArrayList<>(), weak = new ArrayList<>(); List<Long> names = new ArrayList<>();
        int off = 0; long fields = 0; boolean isRef = false;
        for (Cls k = c; k != null; k = classes.get(k.superId)) {
            if ("java.lang.ref.Reference".equals(k.name)) isRef = true;
            for (int i = 0; i < k.fTypes.length; i++) {
                int ty = k.fTypes[i];
                if (ty == 2) {
                    offs.add(off); names.add(k.fNames[i]);
                    weak.add("java.lang.ref.Reference".equals(k.name) && "referent".equals(strings.get(k.fNames[i])) ? 1 : 0);
                }
                off += typeSize(ty); fields += ty == 2 ? REF : typeSize(ty);
            }
        }
        c.isRef = isRef; c.dataSize = off; c.shallow = align8(HDR + fields);
        c.refOffs = offs.stream().mapToInt(Integer::intValue).toArray();
        c.refWeak = weak.stream().mapToInt(Integer::intValue).toArray();
        c.refNames = names.stream().mapToLong(Long::longValue).toArray();
    }

    interface EdgeSink { void edge(int to, boolean weak, long label, int kind); }   // kind 0 字段，1 数组下标，2 静态字段

    /** 重新读第 i 个对象的记录，把它引用的对象逐个交给 sink；顺便返回它自身的大小 */
    static int visit(int i, EdgeSink sink) {
        long p = nodeOff[i]; int t = u1(p++);
        if (t == 0x21) {
            Cls c = classes.get(id(p + idSize + 4)); long data = p + 2L * idSize + 8;
            if (c == null) return align8(HDR);
            if (sink != null) for (int k = 0; k < c.refOffs.length; k++) {
                int to = hGet(id(data + c.refOffs[k]));
                if (to >= 0) sink.edge(to, c.refWeak[k] == 1, c.refNames[k], 0);
            }
            return c.shallow;
        }
        if (t == 0x22) {
            long cnt = u4(p + idSize + 4), data = p + 2L * idSize + 8;
            if (sink != null) for (long k = 0; k < cnt; k++) { int to = hGet(id(data + k * idSize)); if (to >= 0) sink.edge(to, false, k, 1); }
            return align8(ARR_HDR + cnt * REF);
        }
        if (t == 0x23) return align8(ARR_HDR + u4(p + idSize + 4) * typeSize(u1(p + idSize + 8)));
        // 类对象：父类、类加载器、静态字段
        long q = p;
        if (sink != null) for (int k : new int[]{1, 2, 3, 4}) {                  // super、loader、signers、protection domain
            int to = hGet(id(q + idSize + 4 + (long) (k - 1) * idSize)); if (to >= 0) sink.edge(to, false, -k, 2);
        }
        q += 7L * idSize + 8;
        int cp = (int) uN(q, 2); q += 2;
        for (int k = 0; k < cp; k++) { int ty = u1(q + 2); q += 3 + typeSize(ty); }
        int st = (int) uN(q, 2); q += 2;
        for (int k = 0; k < st; k++) {
            long nameId = id(q); int ty = u1(q + idSize);
            if (ty == 2 && sink != null) { int to = hGet(id(q + idSize + 1)); if (to >= 0) sink.edge(to, false, nameId, 2); }
            q += idSize + 1 + typeSize(ty);
        }
        return 0;
    }

    static String nameOf(int i) {
        if (i == n) return "GC Roots";
        long p = nodeOff[i]; int t = u1(p++);
        if (t == 0x20) return "类 " + classes.get(nodeId[i]).name;
        if (t == 0x21) { Cls c = classes.get(id(p + idSize + 4)); return c == null ? "?" : c.name; }
        if (t == 0x22) {                                   // 数组类的名字形如 [Ljava.lang.Object; ，改写成 java.lang.Object[个数]
            Cls c = classes.get(id(p + idSize + 8)); String nm = c == null ? "?" : c.name;
            int dims = 0; while (dims < nm.length() && nm.charAt(dims) == '[') dims++;
            String base = nm.substring(dims);
            if (base.startsWith("L") && base.endsWith(";")) base = base.substring(1, base.length() - 1);
            return base + "[]".repeat(Math.max(0, dims - 1)) + "[" + u4(p + idSize + 4) + "]";
        }
        String[] pn = {"", "", "", "", "boolean", "char", "float", "double", "byte", "short", "int", "long"};
        return pn[u1(p + idSize + 8)] + "[" + u4(p + idSize + 4) + "]";
    }

    /** 读一个 String 对象的内容（只处理单字节编码），读不出来就返回 null */
    static String stringOf(int i) {
        final int[] arr = {-1};
        visit(i, (to, weak, label, kind) -> { if (kind == 0 && "value".equals(strings.get(label))) arr[0] = to; });
        if (arr[0] < 0) return null;
        long p = nodeOff[arr[0]]; if (u1(p) != 0x23) return null;
        long cnt = Math.min(u4(p + 1 + idSize + 4), 200); byte[] b = new byte[(int) cnt];
        for (int k = 0; k < cnt; k++) b[k] = (byte) u1(p + 1 + idSize + 9 + k);
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    static String threadName(long serial) {
        Long tid = threadObj.get(serial); if (tid == null) return "?";
        int ti = hGet(tid); if (ti < 0) return "?";
        final int[] nm = {-1};
        visit(ti, (to, weak, label, kind) -> { if (kind == 0 && "name".equals(strings.get(label))) nm[0] = to; });
        return nm[0] < 0 ? "?" : stringOf(nm[0]);
    }

    static String mb(long b) { return String.format("%.1f MB", b / 1048576.0); }

    public static void main(String[] args) throws Exception {
        int top = args.length > 1 ? Integer.parseInt(args[1]) : 8;
        long t0 = System.currentTimeMillis();
        try (RandomAccessFile f = new RandomAccessFile(args[0], "r")) {
            fileSize = f.length(); maps = new MappedByteBuffer[(int) ((fileSize + (1 << 30) - 1) >>> 30)];
            for (int i = 0; i < maps.length; i++) maps[i] = f.getChannel().map(FileChannel.MapMode.READ_ONLY, (long) i << 30, Math.min(1L << 30, fileSize - ((long) i << 30)));
        }
        long p = 0; while (u1(p) != 0) p++;
        idSize = (int) u4(p + 1); p += 1 + 4 + 8;
        // ---- 第一遍：字符串、类、对象、根 ----
        while (p < fileSize) {
            int tag = u1(p); long len = u4(p + 5), body = p + 9;
            if (tag == 0x01) { byte[] b = new byte[(int) (len - idSize)]; for (int i = 0; i < b.length; i++) b[i] = (byte) u1(body + idSize + i); strings.put(id(body), new String(b, StandardCharsets.UTF_8)); }
            else if (tag == 0x02) classNameId.put(id(body + 4), id(body + 4 + idSize + 4));
            else if (tag == 0x0C || tag == 0x1C) { long q = body, end = body + len; while (q < end) q = scan(q); }
            p = body + len;
        }
        for (Cls c : classes.values()) { String s = strings.get(classNameId.getOrDefault(c.id, 0L)); c.name = s == null ? "?" : s.replace('/', '.'); }
        for (Cls c : classes.values()) layout(c);
        hInit(n); for (int i = 0; i < n; i++) hPut(nodeId[i], i);
        // ---- 第二遍：对象大小与引用 ----
        shallow = new int[n + 1];
        int[] deg = new int[n + 2];
        final long[] edges = {0};
        for (int i = 0; i < n; i++) { final int from = i; shallow[i] = visit(i, (to, weak, label, kind) -> { deg[from + 1]++; edges[0]++; }); }
        int rootNode = n; BitSet isRoot = new BitSet(n);
        for (long[] r : roots) { int ri = hGet(r[0]); if (ri >= 0 && !isRoot.get(ri)) { isRoot.set(ri); deg[rootNode + 1]++; edges[0]++; } }
        if (edges[0] > Integer.MAX_VALUE - 8) throw new IllegalStateException("引用太多，这个小工具处理不了");
        int E = (int) edges[0];
        int[] sStart = new int[n + 2]; for (int i = 0; i <= n; i++) sStart[i + 1] = sStart[i] + deg[i + 1];
        int[] succ = new int[E], fill = Arrays.copyOf(sStart, n + 1); BitSet weakEdge = new BitSet(E);
        for (int i = 0; i < n; i++) { final int from = i; visit(i, (to, weak, label, kind) -> { int pos = fill[from]++; succ[pos] = to; if (weak) weakEdge.set(pos); }); }
        for (int ri = isRoot.nextSetBit(0); ri >= 0; ri = isRoot.nextSetBit(ri + 1)) succ[fill[rootNode]++] = ri;
        long totalShallow = 0; for (int i = 0; i < n; i++) totalShallow += shallow[i];
        System.out.printf("读到 %d 个对象（含 %d 个类），%d 条引用，对象自身大小合计 %s，耗时 %.1f 秒%n", n, classes.size(), E, mb(totalShallow), (System.currentTimeMillis() - t0) / 1000.0);

        // ---- 按类统计自身大小（等同于类直方图），只看前几名 ----
        Map<String, long[]> byClass = new HashMap<>();
        for (int i = 0; i < n; i++) { String nm = nameOf(i).replaceAll("\\[\\d+\\]$", "[]"); long[] v = byClass.computeIfAbsent(nm, k -> new long[2]); v[0]++; v[1] += shallow[i]; }
        System.out.println("\n按类统计对象自身的大小（前 5 名）：");
        byClass.entrySet().stream().sorted((x, y) -> Long.compare(y.getValue()[1], x.getValue()[1])).limit(5)
                .forEach(e -> System.out.printf("  %-34s %,10d 个  %10s%n", e.getKey(), e.getValue()[0], mb(e.getValue()[1])));

        // ---- 深度优先，得到逆后序编号 ----
        int V = n + 1; int[] rpo = new int[V]; Arrays.fill(rpo, -1); int[] order = new int[V]; int cnt = 0;
        int[] stack = new int[V], iter = new int[V]; int sp = 0; boolean[] seen = new boolean[V];
        stack[0] = rootNode; iter[0] = sStart[rootNode]; seen[rootNode] = true; sp = 1;
        while (sp > 0) {
            int v = stack[sp - 1];
            if (iter[sp - 1] < sStart[v + 1]) { int w = succ[iter[sp - 1]++]; if (!seen[w]) { seen[w] = true; stack[sp] = w; iter[sp] = sStart[w]; sp++; } }
            else { order[cnt++] = v; sp--; }
        }
        int reach = cnt; int[] byRpo = new int[reach];
        for (int i = 0; i < reach; i++) { int v = order[reach - 1 - i]; rpo[v] = i; byRpo[i] = v; }
        // ---- 反向边（只保留可达对象之间的） ----
        int[] pStart = new int[reach + 1];
        for (int v = 0; v < V; v++) if (rpo[v] >= 0) for (int e = sStart[v]; e < sStart[v + 1]; e++) pStart[rpo[succ[e]] + 1]++;
        for (int i = 0; i < reach; i++) pStart[i + 1] += pStart[i];
        int[] pred = new int[pStart[reach]], pf = Arrays.copyOf(pStart, reach);
        for (int v = 0; v < V; v++) if (rpo[v] >= 0) for (int e = sStart[v]; e < sStart[v + 1]; e++) pred[pf[rpo[succ[e]]]++] = rpo[v];
        // ---- 迭代求直接支配者（Cooper、Harvey、Kennedy 的算法），全部用逆后序编号 ----
        int[] idom = new int[reach]; Arrays.fill(idom, -1); idom[0] = 0; boolean changed = true; int rounds = 0;
        while (changed) {
            changed = false; rounds++;
            for (int b = 1; b < reach; b++) {
                int ni = -1;
                for (int e = pStart[b]; e < pStart[b + 1]; e++) {
                    int q = pred[e]; if (idom[q] < 0) continue;
                    if (ni < 0) ni = q; else { int x = q, y = ni; while (x != y) { while (x > y) x = idom[x]; while (y > x) y = idom[y]; } ni = x; }
                }
                if (idom[b] != ni) { idom[b] = ni; changed = true; }
            }
        }
        long[] retained = new long[reach];
        for (int i = 0; i < reach; i++) retained[i] = byRpo[i] == rootNode ? 0 : shallow[byRpo[i]];
        for (int i = reach - 1; i > 0; i--) retained[idom[i]] += retained[i];
        long live = retained[0];
        System.out.printf("%n从 GC Roots 可达的对象 %d 个，合计 %s（支配关系迭代了 %d 轮）%n", reach - 1, mb(live), rounds);

        // ---- 顶层：直接支配者是“根”的对象，按独占大小排序 ----
        Integer[] tops = new Integer[reach - 1]; int tc = 0;
        for (int i = 1; i < reach; i++) if (idom[i] == 0) tops[tc++] = i;
        Integer[] tl = Arrays.copyOf(tops, tc);
        Arrays.sort(tl, (x, y) -> Long.compare(retained[y], retained[x]));
        System.out.println("\n独占内存最多的顶层对象（自身大小 / 独占大小 / 占可达对象的比例）：");
        for (int k = 0; k < Math.min(top, tl.length); k++) { int i = tl[k]; System.out.printf("  %-50s %10s %10s %5.1f%%%n", nameOf(byRpo[i]), mb(shallow[byRpo[i]]), mb(retained[i]), 100.0 * retained[i] / live); }

        // ---- 从第一名往下，每层挑独占最大的孩子，直到内存分散开 ----
        int[] bigChild = new int[reach]; Arrays.fill(bigChild, -1); int[] kids = new int[reach];
        for (int i = 1; i < reach; i++) { int d = idom[i]; kids[d]++; if (bigChild[d] < 0 || retained[i] > retained[bigChild[d]]) bigChild[d] = i; }
        System.out.println("\n沿着第一名往下，每层只看独占最大的那个被支配对象：");
        int cur = tl[0], depth = 0;
        while (cur >= 0 && depth < 12) {
            System.out.printf("  %s%-46s 独占 %10s，直接支配 %,d 个对象%n", "  ".repeat(depth), nameOf(byRpo[cur]), mb(retained[cur]), kids[cur]);
            int c = bigChild[cur];
            if (c < 0 || retained[c] < retained[cur] / 2) { if (c >= 0) System.out.printf("  %s（最大的一个是 %s，独占 %s：内存从这里分散开）%n", "  ".repeat(depth + 1), nameOf(byRpo[c]), mb(retained[c])); break; }
            cur = c; depth++;
        }
        int target = byRpo[cur];
        String find = System.getProperty("find");            // -Dfind=类名片段：列出这类对象里独占最大的 5 个
        if (find != null) {
            List<Integer> hit = new ArrayList<>();
            for (int i = 1; i < reach; i++) if (nameOf(byRpo[i]).contains(find)) hit.add(i);
            hit.sort((x, y) -> Long.compare(retained[y], retained[x]));
            System.out.println("\n类名包含 " + find + " 的对象共 " + hit.size() + " 个，独占最大的几个：");
            for (int k = 0; k < Math.min(5, hit.size()); k++) System.out.printf("  %-50s 自身 %10s，独占 %10s%n", nameOf(byRpo[hit.get(k)]), mb(shallow[byRpo[hit.get(k)]]), mb(retained[hit.get(k)]));
            if (!hit.isEmpty()) target = byRpo[hit.get(0)];      // 下面的引用链改为指向其中独占最大的那个
        }

        // ---- 最短引用链：广度优先，不走弱引用 ----
        int[] from = new int[V]; Arrays.fill(from, -1); int[] queue = new int[V]; int qh = 0, qt = 0;
        queue[qt++] = rootNode; from[rootNode] = rootNode;
        while (qh < qt && from[target] < 0) {
            int v = queue[qh++];
            for (int e = sStart[v]; e < sStart[v + 1]; e++) { if (weakEdge.get(e)) continue; int w = succ[e]; if (from[w] < 0) { from[w] = v; queue[qt++] = w; } }
        }
        System.out.println("\n从 GC Roots 到 " + nameOf(target) + " 的最短引用链：");
        if (from[target] < 0) { System.out.println("  （只能经由弱引用到达）"); return; }
        List<Integer> path = new ArrayList<>(); for (int v = target; v != rootNode; v = from[v]) path.add(v);
        java.util.Collections.reverse(path);
        int first = path.get(0); String why = "";
        String[] rn = new String[256]; rn[0xFF] = "未知"; rn[1] = "JNI 全局引用"; rn[2] = "JNI 局部引用"; rn[3] = "栈帧里的局部变量"; rn[4] = "本地方法栈"; rn[5] = "系统类"; rn[6] = "线程块"; rn[7] = "被用作锁的对象"; rn[8] = "线程对象";
        for (long[] r : roots) if (hGet(r[0]) == first) { why = rn[(int) r[1]] + (r[2] >= 0 && r[1] != 5 ? "，线程 " + threadName(r[2]) : ""); if (r[1] != 5) break; }
        System.out.printf("  根（%s）：%s%n", why, nameOf(first));
        for (int k = 1; k < path.size(); k++) {
            final int src = path.get(k - 1), dst = path.get(k); final String[] lab = {"?"};
            visit(src, (to, weak, label, kind) -> { if (to == dst && "?".equals(lab[0])) lab[0] = kind == 1 ? "[" + label + "]" : label < 0 ? new String[]{"", "父类", "类加载器", "签名者", "保护域"}[(int) -label] : (kind == 2 ? "静态字段 " : "字段 ") + strings.get(label); });
            System.out.printf("  %s└─ %s → %s%n", "  ".repeat(k - 1), lab[0], nameOf(dst));
        }
    }
}
