/** 单父接口的参数投影. JDK 25 --release 17 -g, D8 36.0.0 --min-api 21. */
interface FieldReader<T> {
    // 与具体 String 重载分离, 避免凭擦除后的 Object 选错实现.
    T choose(T value);

    // 同元数重载.
    T choose(String value);
}

/** 只继承一个携带参数的接口. */
interface FieldSource<T> extends FieldReader<T> {
}

/** 字段签名, 迭代器和泛型接口调用的复编样本. */
public final class FieldCalls {
    // 检查非 ASCII, 空字符和代理对的 MUTF-8 解码.
    public static final String TEXT = "字段\0\n\"🌱";
    // 参数化声明的擦除结果不能变成提前检查的数组.
    public static java.util.Map<String, int[]> cache;
    // 来自实例字段的迭代器保留类型实参.
    public java.util.List<String> names;

    /** 读取后在原始转换点收窄. */
    public static int[] find(String key) {
        return cache.get(key);
    }

    /** 写入参数符合签名, 不需要先转换为 Object. */
    public static void save(String key, int[] value) {
        cache.put(key, value);
    }

    /** 从字段传播元素类型到迭代器. */
    public java.util.Iterator<String> items() {
        return names.iterator();
    }

    /** 不能用同元数的 String 重载代替接口继承的泛型方法. */
    public static Integer choose(FieldSource<Integer> source, Integer value) {
        return source.choose(value);
    }
}
