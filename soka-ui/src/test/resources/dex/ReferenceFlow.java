import java.util.Iterator;

/** 引用操作样本. 使用 JDK 25 javac --release 17 -g 和 D8 36.0.0 的 --debug 或 --release 生成. */
public class ReferenceFlow {
    // 记录强转前后各自完成的更新.
    public static volatile int stage;

    /** 强转为字符串, 保留空引用和对象身份. */
    public static String castString(Object value) {
        return (String) value;
    }

    /** 强转为一维基本类型数组. */
    public static int[] castArray(Object value) {
        return (int[]) value;
    }

    /** 判断是否为字符串. */
    public static boolean isString(Object value) {
        return value instanceof String;
    }

    /** 区分 int 数组与其他数组类型. */
    public static boolean isArray(Object value) {
        return value instanceof int[];
    }

    /** 将 next 的引用结果就地替换为布尔判断结果. */
    public static boolean sameSlot(Iterator it) {
        return it.next() instanceof String;
    }

    /** 强转抛错时仅保留第一次更新. */
    public static String ordered(Object value) {
        stage = stage + 1;
        String text = (String) value;
        stage = stage + 2;
        return text;
    }

    // 标识 Object 重载.
    private static int pick(Object value) {
        return 1;
    }

    // 标识 String 重载.
    private static int pick(String value) {
        return 2;
    }

    /** 同一强转结果分别按 Object 和 String 的静态类型选择重载. */
    public static int choose(Object value) {
        String text = (String) value;
        return pick((Object) text) - pick(text);
    }

    /** 从原始迭代器逐个读取字符串并累加长度. */
    public static int totalLength(Iterator it) {
        int count = 0;
        while (it.hasNext()) {
            String text = (String) it.next();
            count += text.length();
        }
        return count;
    }
}
