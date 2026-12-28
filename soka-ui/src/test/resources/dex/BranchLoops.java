/** 循环与短路分支样本. 使用 javac --release 17 -g 和 D8 36.0.0 的 --debug 或 --release 生成. */
public final class BranchLoops {
    /** 仅在下标小于给定长度时读取数组, 遇到不小于阈值的元素或 NaN 时停止. */
    public static int search(float[] values, int length, float threshold) {
        int index = 0;
        while (index < length && values[index] < threshold) {
            index++;
        }
        return index;
    }

    /** 低于下界时直接返回下界, 否则使用 Math.min 限制上界. */
    public static float clamp(float value, float min, float max) {
        if (value < min) {
            return min;
        }
        return Math.min(value, max);
    }

    /** 通过短路与判断双精度值是否落在闭区间内. */
    public static boolean between(double v, double lo, double hi) {
        return v >= lo && v <= hi;
    }

    /** 通过短路或判断至少一个输入是否为真. */
    public static boolean either(boolean a, boolean b) {
        return a || b;
    }

    /** 先排除空目标, 再按目标的 equals 语义返回首个匹配下标. */
    public static int indexOf(CharSequence[] values, CharSequence value) {
        if (value == null) {
            return -1;
        }
        for (int i = 0; i < values.length; i++) {
            if (value.equals(values[i])) {
                return i;
            }
        }
        return -1;
    }
}
