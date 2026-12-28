package example;

/** 引用循环样本. javac --release 17 -g, D8 36.0.0 分别输出 debug 和 release. */
public final class ReferenceLoop {
    /** 空数组保留初值, 数组中的 null 也是有效结果. */
    public static String last(String[] values, String fallback) {
        String result = fallback;
        for (int i = 0; i < values.length; i++) {
            result = values[i];
        }
        return result;
    }

    /** 只在非空元素上更新, 连续的空元素需要沿用上次结果. */
    public static String present(String[] values) {
        String result = null;
        for (int i = 0; i < values.length; i++) {
            if (values[i] != null) {
                result = values[i];
            }
        }
        return result;
    }

    /** 数组引用也必须保留对象身份. */
    public static int[] row(int[][] rows, int[] fallback) {
        int[] result = fallback;
        for (int i = 0; i < rows.length; i++) {
            result = rows[i];
        }
        return result;
    }

    /** 入口和回边分别提供 Object 和 String. */
    public static Object mixed(String[] values, Object fallback) {
        Object result = fallback;
        for (int i = 0; i < values.length; i++) {
            result = values[i];
        }
        return result;
    }
}
