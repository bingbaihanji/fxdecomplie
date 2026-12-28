/** 静态字段样本. 使用 JDK 25 javac --release 17 -g 和 D8 36.0.0 的 --debug 或 --release 生成. */
public class StaticFlow {
    // 调用前后必须分别读取的值.
    public static volatile int number;
    // 占用两个寄存器的整数.
    public static long count;
    // 与 int 共用操作码的浮点数.
    public static float ratio;
    // 与 long 共用操作码的浮点数.
    public static double weight;
    // 独立的四种窄字段.
    public static boolean enabled;
    public static byte level;
    public static char symbol;
    public static short offset;
    // 类初始化时先创建数组, 再通过普通引用保留它的身份.
    public static int[] array = new int[size()];
    public static Object reference = array;

    // 让数组长度来自调用结果, 不使用编码的静态初值.
    private static int size() {
        return 3;
    }

    /** 更新 volatile 字段并返回旧值. */
    public static int putInt(int value) {
        int previous = number;
        number = value;
        return previous;
    }

    /** 替换并返回原有的长整数. */
    public static long putLong(long value) {
        long previous = count;
        count = value;
        return previous;
    }

    /** 替换并返回原有的单精度浮点数. */
    public static float putFloat(float value) {
        float previous = ratio;
        ratio = value;
        return previous;
    }

    /** 替换并返回原有的双精度浮点数. */
    public static double putDouble(double value) {
        double previous = weight;
        weight = value;
        return previous;
    }

    /** 替换并返回原有的布尔值. */
    public static boolean putBoolean(boolean value) {
        boolean previous = enabled;
        enabled = value;
        return previous;
    }

    /** 替换并返回原有的有符号字节. */
    public static byte putByte(byte value) {
        byte previous = level;
        level = value;
        return previous;
    }

    /** 替换并返回原有的无符号字符. */
    public static char putChar(char value) {
        char previous = symbol;
        symbol = value;
        return previous;
    }

    /** 替换并返回原有的有符号短整数. */
    public static short putShort(short value) {
        short previous = offset;
        offset = value;
        return previous;
    }

    /** 替换普通引用并返回旧引用, 不改变数组字段. */
    public static Object putObject(Object value) {
        Object previous = reference;
        reference = value;
        return previous;
    }

    /** 替换数组并返回旧数组, 不改变普通引用字段. */
    public static int[] putArray(int[] value) {
        int[] previous = array;
        array = value;
        return previous;
    }

    /** 两次 volatile 读取不可合并. */
    public static int readTwice() {
        return number + number;
    }

    /** 用差值区分调用前后的两次读取. */
    public static int readAcrossCall(int value) {
        int before = number;
        putInt(value);
        return before - number;
    }
}
