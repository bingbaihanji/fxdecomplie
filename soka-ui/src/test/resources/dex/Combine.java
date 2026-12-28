package sample;

/** 相同循环结构采用不同数组顺序, 上界和重载. */
public final class Combine {
    public static void lower(float[] out, float[] a, float[] b) {
        for (int i = 0; i < a.length; i++) {
            out[i] = Math.min(b[i], a[i]);
        }
    }

    public static void higher(int[] x, int[] y, int[] target) {
        for (int i = 0; i < target.length; i++) {
            target[i] = Math.max(x[i], y[i]);
        }
    }
}
