/** 数组循环样本. 使用 javac --release 17 -g 和 D8 36.0.0 的 --debug 或 --release 生成. */
public final class ArrayFlow {
    // 将浮点刻度提升为 double 后格式化.
    private String format(float x, java.text.DecimalFormat d) {
        return d.format((double) x);
    }

    /** 按刻度顺序调用实例方法并写入新建的标签数组. */
    public String[] labels(float[] ticks, java.text.DecimalFormat d) {
        final String[] labels = new String[ticks.length];
        for (int i = 0; i < ticks.length; i++) {
            labels[i] = format(ticks[i], d);
        }
        return labels;
    }

    /** 按源数组长度逐项复制到目标数组. */
    public static void copy(int[] a, int[] b) {
        for (int i = 0; i < a.length; i++) {
            b[i] = a[i];
        }
    }

    /** 将浮点乘积写入等长的新数组. */
    public static float[] scale(float[] a, float gain) {
        float[] out = new float[a.length];
        for (int i = 0; i < a.length; i++) {
            out[i] = a[i] * gain;
        }
        return out;
    }

    /** 从 n 到 1 逆序写入下标值, 保留第 0 项. */
    public static void reverseStep(int[] a, int n) {
        for (int i = n; i > 0; i--) {
            a[i] = i;
        }
    }
}
