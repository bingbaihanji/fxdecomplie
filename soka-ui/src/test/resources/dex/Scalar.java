/** 用直线运算和静态调用约束 DEX 标量常量的类型. */
public final class Scalar {
    /** 单精度加法使用两个独立的输入. */
    public static float add(float left, float right) {
        return left + right;
    }

    /** 双精度减法保留操作数顺序. */
    public static double subtract(double left, double right) {
        return left - right;
    }

    /** 将整数转换为单精度值. */
    public static float toFloat(int value) {
        return (float) value;
    }

    /** 通过乘法确定单精度常量的类型. */
    public static float scale(float value) {
        return value * 1.25f;
    }

    /** 通过除法确定双精度宽常量的类型. */
    public static double divide(double value) {
        return value / 2.5;
    }

    /** 让超出整型范围的长整数参与加法. */
    public static long offset(long value) {
        return value + 4_294_967_297L;
    }

    /** 通过静态方法的形参约束布尔常量. */
    public static boolean passTrue() {
        return echoBoolean(true);
    }

    /** 通过静态方法的形参约束空引用. */
    public static Object passNull() {
        return echoObject(null);
    }

    /** 原样返回布尔实参. */
    public static boolean echoBoolean(boolean value) {
        return value;
    }

    /** 原样返回引用实参. */
    public static Object echoObject(Object value) {
        return value;
    }
}
