/** DEX 条件判断和分支选择样本. */
public final class Choices {
    /** 判断整数是否为正数. */
    public static boolean positive(int number) {
        return number > 0;
    }

    /** 判断字符串引用是否为空引用. */
    public static boolean missing(String value) {
        return value == null;
    }

    /** 根据开关选择整数. */
    public static int choose(boolean enabled, int left, int right) {
        return enabled ? left : right;
    }

    /** 根据开关选择字符串引用. */
    public static String select(boolean enabled, String left, String right) {
        return enabled ? left : right;
    }

    /** 返回布尔值的反值. */
    public static boolean inverted(boolean flag) {
        return !flag;
    }
}
