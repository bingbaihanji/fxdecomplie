/** 泛型签名与引用合流样本. 使用 javac --release 17 -g 和 D8 36.0.0 的 --debug 或 --release 生成. */
public final class GenericPhi {
    /** 根据条件选择同一类型变量的两个输入之一. */
    public static <T> T choose(boolean flag, T a, T b) {
        return flag ? a : b;
    }

    /** 原样返回带数值上界的输入. */
    public static <T extends Number> T identity(T input) {
        return input;
    }

    /** 保留列表的字符串类型实参. */
    public static java.util.List<String> list(java.util.List<String> input) {
        return input;
    }

    /** 不带泛型签名时以 Object 接收不同类型的分支. */
    public static Object fallback(boolean flag, String a, Object b) {
        return flag ? a : b;
    }

    /** 根据条件返回泛型输入或空引用. */
    public static <T> T orNull(boolean flag, T value) {
        return flag ? value : null;
    }
}
