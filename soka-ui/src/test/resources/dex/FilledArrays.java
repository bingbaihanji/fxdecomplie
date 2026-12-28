/** D8 36.0.0, min-api 21. 对照固定参数及连续寄存器的数组构造. */
public class FilledArrays {
    public static int[] pair(int a, int b) {
        return new int[]{b, a, b};
    }

    public static int[] range(int a, int b, int c, int d, int e, int f) {
        return new int[]{a, b, c, d, e, f};
    }

    public static Object[] refs(Object a, Object b) {
        return new Object[]{a, b, a};
    }
}
