import java.lang.invoke.VarHandle;
import jdk.internal.vm.annotation.Contended;

/**
 * 专题 9 实验的一部分：让 JVM 自己把两个字段隔开（所有名称均为虚构）。
 * @Contended 是 JDK 内部的注解，编译要加 --add-exports java.base/jdk.internal.vm.annotation=ALL-UNNAMED，
 * 运行要加 -XX:-RestrictContended，否则它对应用自己的类不起作用。写法见 t09.sh。
 */
public final class ContendedPair implements CasExp.Pair {
    @Contended("a") volatile long a;
    @Contended("b") volatile long b;
    static final VarHandle A = CasExp.vh(ContendedPair.class, "a"), B = CasExp.vh(ContendedPair.class, "b");
    public void incA() { A.getAndAdd(this, 1L); }
    public void incB() { B.getAndAdd(this, 1L); }
    public long a() { return a; }
    public long b() { return b; }
    public String where() { return "同一个对象里，两个字段都标了 @Contended，偏移量 " + CasExp.off(ContendedPair.class, "a") + " 和 " + CasExp.off(ContendedPair.class, "b"); }
}
