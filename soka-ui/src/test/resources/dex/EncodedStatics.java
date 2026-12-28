import java.util.Map;

/** JDK 25 javac --release 17 -g, D8 36.0.0 --min-api 21, 分别使用 --debug 和 --release. */
public class EncodedStatics {
    // 非零常量覆盖八种基本类型, 包括有符号窄整数和高位非零的长整数.
    public static final boolean ENABLED = true;
    public static final byte LEVEL = -7;
    public static final short OFFSET = -300;
    public static final char SYMBOL = '\uabcd';
    public static final int LIMIT = 70000;
    public static final long COUNT = 5000000000L;
    public static final float RATIO = 1.25f;
    public static final double WEIGHT = -3.5;
    // 普通字符串不依赖拼接或转义.
    public static final String LABEL = "encoded";

    // 按字段名排序后, 默认常量都在 WEIGHT 之前, 只有 groups 和 mutable 省略初值.
    public static final boolean DISABLED = false;
    public static final int DEFAULT_LIMIT = 0;
    public static final byte DEFAULT_BYTE = 0;
    public static final short DEFAULT_SHORT = 0;
    public static final char DEFAULT_CHAR = 0;
    public static final long DEFAULT_LONG = 0L;
    public static final float DEFAULT_FLOAT = 0.0f;
    public static final double DEFAULT_DOUBLE = 0.0;

    // 编码前缀中的零只是占位, 实际值来自静态块.
    public static final int CAPTURED;
    // 先读取默认值计算快照, 再写入最终值.
    public static int mutable;
    // 保留字段签名, 不引入集合构造或数组操作.
    public static Map<String, int[]> groups;

    static {
        // 从字段读取初值, 避免 D8 release 把整个静态块折叠为常量.
        CAPTURED = mutable + 7;
        mutable = 19;
    }
}
