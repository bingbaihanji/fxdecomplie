import java.util.Collections;
import java.util.List;
import java.util.Map;

/** 泛型调用样本. 使用 javac --release 17 -g 和 D8 36.0.0 的 --debug 或 --release 生成. */
public final class GenericCalls {
    /** 读取指定位置的元素, 返回类型擦除为 Object. */
    public static <T> T first(List<T> xs, int i) {
        return xs.get(i);
    }

    /** 读取字符串元素并在方法内检查实际类型. */
    public static String text(List<String> xs, int i) {
        return xs.get(i);
    }

    /** 读取带通配符上界的元素并检查 Number 类型. */
    public static Number upper(List<? extends Number> xs, int i) {
        return xs.get(i);
    }

    /** 将输入包装为保留元素类型的单元素列表. */
    public static <T> List<T> wrap(T v) {
        return Collections.singletonList(v);
    }

    /** 按键读取映射值, 保留键和值各自的类型变量. */
    public static <K, V> V lookup(Map<K, V> map, K key) {
        return map.get(key);
    }

    /** 通过迭代器调用链读取首个元素. */
    public static <T> T next(List<T> xs) {
        return xs.iterator().next();
    }
}
