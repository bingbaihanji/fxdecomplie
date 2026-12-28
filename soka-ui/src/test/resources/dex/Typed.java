/** 覆盖 DEX 参数槽位, 不同类型的返回指令和实例字段读写. */
public final class Typed {
    static {
        empty();
    }

    // 布尔字段
    private boolean enabled;
    // 长整型字段
    private long count;
    // 双精度字段
    private double weight;
    // 引用字段
    private String text;

    /** 原样返回布尔值. */
    public static boolean echoBoolean(boolean value) {
        return value;
    }

    /** 原样返回字节. */
    public static byte echoByte(byte value) {
        return value;
    }

    /** 原样返回短整型值. */
    public static short echoShort(short value) {
        return value;
    }

    /** 原样返回字符. */
    public static char echoChar(char value) {
        return value;
    }

    /** 原样返回整数. */
    public static int echoInt(int value) {
        return value;
    }

    /** 原样返回长整数. */
    public static long echoLong(long value) {
        return value;
    }

    /** 原样返回单精度值. */
    public static float echoFloat(float value) {
        return value;
    }

    /** 原样返回双精度值. */
    public static double echoDouble(double value) {
        return value;
    }

    /** 原样返回字符串引用. */
    public static String echoString(String value) {
        return value;
    }

    /** 原样返回对象引用. */
    public static Object echoObject(Object value) {
        return value;
    }

    /** 原样返回二维数组引用. */
    public static int[][] echoMatrix(int[][] value) {
        return value;
    }

    /** 覆盖无返回值的空方法. */
    public static void empty() {
    }

    /** 跨过两个宽参数后返回最后一个整数. */
    public static int last(int first, long count, double weight, int value) {
        return value;
    }

    /** 返回布尔真值. */
    public static boolean constantTrue() {
        return true;
    }

    /** 返回布尔假值. */
    public static boolean constantFalse() {
        return false;
    }

    /** 返回空引用. */
    public static Object constantNull() {
        return null;
    }

    /** 返回超出整型范围的负长整数. */
    public static long constantLong() {
        return -1234567890123L;
    }

    /** 返回单精度小数. */
    public static float constantFloat() {
        return 1.25f;
    }

    /** 返回双精度小数. */
    public static double constantDouble() {
        return -3.125;
    }

    /** 读取布尔字段. */
    public boolean isEnabled() {
        return enabled;
    }

    /** 写入布尔字段. */
    public void setEnabled(boolean value) {
        enabled = value;
    }

    /** 读取长整型字段. */
    public long getCount() {
        return count;
    }

    /** 写入长整型字段. */
    public void setCount(long value) {
        count = value;
    }

    /** 读取双精度字段. */
    public double getWeight() {
        return weight;
    }

    /** 写入双精度字段. */
    public void setWeight(double value) {
        weight = value;
    }

    /** 读取字符串字段. */
    public String getText() {
        return text;
    }

    /** 写入字符串字段. */
    public void setText(String value) {
        text = value;
    }
}
