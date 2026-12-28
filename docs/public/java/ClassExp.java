import java.lang.management.ClassLoadingMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 专题 6（前半）：类加载的几个小实验。
 * 用法：java ClassExp <模式> [参数]
 *   order              什么时候加载、什么时候初始化；静态初始化失败以后会怎样
 *   loaders            几个类分别是谁加载的
 *   identity <jar>     同一份 class 文件由两个加载器各加载一次，是不是同一个类
 *   leak <jar> <leak|ok> <次数>   反复“加载插件”，留不留住插件对象，对元空间的影响
 *   reflect            同一个方法反射调用 20 次（配合 -Xlog:class+load 看有没有生成新的类）
 */
public class ClassExp {
    static class Config {
        static final int MAX = 100;                       // 编译期常量
        static final long START = System.nanoTime();      // 运行时才能算出来
        static { System.out.println("    [Config 的静态初始化执行了]"); }
    }

    static class Broken {
        static final int[] TABLE = load();
        static int[] load() { throw new IllegalStateException("配置文件缺失"); }
        static int size() { return TABLE.length; }
    }

    static final List<Object> registry = new ArrayList<>();   // 存活很久的“全局注册表”

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "order" -> order();
            case "loaders" -> loaders();
            case "identity" -> identity(a[1]);
            case "leak" -> leak(a[1], a[2].equals("leak"), Integer.parseInt(a[3]));
            case "reflect" -> reflect();
            default -> System.out.println("不认识的模式");
        }
    }

    static void order() {
        System.out.println("1) 声明一个 Config 类型的变量，不创建对象");
        Config c = null;
        System.out.println("2) 读编译期常量 Config.MAX = " + Config.MAX);
        System.out.println("3) 读 Config.START");
        long s = Config.START;
        System.out.println("4) 再读一次 Config.START" + (s == Config.START ? "" : "?") + (c == null ? "" : "?"));
        for (int i = 1; i <= 2; i++) {
            System.out.println((4 + i) + ") 第 " + i + " 次使用 Broken");
            try { Broken.size(); } catch (Throwable t) {
                System.out.println("    " + t);
                if (t.getCause() != null) System.out.println("    原因：" + t.getCause());
            }
        }
    }

    static void loaders() throws Exception {
        for (Class<?> k : new Class<?>[]{String.class, java.sql.Connection.class, ClassExp.class}) {
            StringBuilder sb = new StringBuilder(k.getName() + " ← ");
            ClassLoader l = k.getClassLoader();
            if (l == null) sb.append("启动类加载器（用 null 表示）");
            for (; l != null; l = l.getParent()) sb.append(l.getName() == null ? l.getClass().getName() : l.getName()).append(l.getParent() == null ? "，它的上级是启动类加载器" : "，它的上级是 ");
            System.out.println(sb);
        }
    }

    static void identity(String jar) throws Exception {
        URL[] urls = {Path.of(jar).toUri().toURL()};
        try (URLClassLoader l1 = new URLClassLoader("加载器甲", urls, null); URLClassLoader l2 = new URLClassLoader("加载器乙", urls, null)) {
            Class<?> c1 = l1.loadClass("demo.codec.Codec"), c2 = l2.loadClass("demo.codec.Codec");
            System.out.println("类名相同：" + c1.getName().equals(c2.getName()) + "；是同一个类：" + (c1 == c2));
            Object o1 = c1.getDeclaredConstructor().newInstance();
            try { c2.getMethod("asCodec", Object.class).invoke(null, o1); }      // 让“乙”加载的 Codec 去强转“甲”加载的 Codec 对象
            catch (java.lang.reflect.InvocationTargetException e) { System.out.println(e.getCause()); }
        }
    }

    /** 每次热更新新建一个这样的加载器：自己定义插件类，其余的类交给上级 */
    static final class PluginLoader extends ClassLoader {
        private final byte[] bytes;
        PluginLoader(byte[] bytes, ClassLoader parent) { super("插件加载器", parent); this.bytes = bytes; }
        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (!name.equals("demo.plugin.MeterRule")) throw new ClassNotFoundException(name);
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    static void leak(String jar, boolean leak, int times) throws Exception {
        byte[] bytes;                                       // 先把插件类的字节码读出来，后面每次都用一个新的加载器去定义它
        try (URLClassLoader tmp = new URLClassLoader(new URL[]{Path.of(jar).toUri().toURL()}, null);
             var in = tmp.getResourceAsStream("demo/plugin/MeterRule.class")) { bytes = in.readAllBytes(); }
        ClassLoadingMXBean cl = ManagementFactory.getClassLoadingMXBean();
        for (int i = 1; i <= times; i++) {
            ClassLoader loader = new PluginLoader(bytes, ClassExp.class.getClassLoader());
            Object plugin = loader.loadClass("demo.plugin.MeterRule").getDeclaredConstructor().newInstance();
            if (leak) registry.add(plugin);                 // “注册”之后没有对应的注销
            if (i % (times / 10) == 0) {
                long meta = 0, ccs = 0;
                for (MemoryPoolMXBean p : ManagementFactory.getMemoryPoolMXBeans()) {
                    if (p.getName().equals("Metaspace")) meta = p.getUsage().getUsed();
                    if (p.getName().equals("Compressed Class Space")) ccs = p.getUsage().getUsed();
                }
                System.out.printf("加载了 %5d 次插件：现有类 %5d 个，累计卸载 %5d 个，元空间已用 %5.1f MB（其中类空间 %4.1f MB）%n",
                        i, cl.getLoadedClassCount(), cl.getUnloadedClassCount(), meta / 1048576.0, ccs / 1048576.0);
            }
        }
        if (Boolean.getBoolean("hold")) { System.out.println("READY pid=" + ProcessHandle.current().pid()); Thread.sleep(60_000); }
    }

    public static int twice(int x) { return x * 2; }

    static void reflect() throws Exception {
        Method m = ClassExp.class.getMethod("twice", int.class);
        int s = 0;
        for (int i = 0; i < 20; i++) s += (int) m.invoke(null, i);
        System.out.println("反射调用了 20 次，结果 " + s);
    }
}
