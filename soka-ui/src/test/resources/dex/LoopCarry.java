/** 循环回边样本. 使用 javac --release 17 -g 和 D8 36.0.0 的 --debug 或 --release 生成. */
public final class LoopCarry {
    /** 按下标顺序累加整数, 保留溢出语义. */
    public static int sum(int[] a) {
        int total = 0;
        for (int i = 0; i < a.length; i++) {
            total += a[i];
        }
        return total;
    }

    /** 每轮以单精度累加当前元素. */
    public static float sumFloat(float[] a) {
        float total = 0.0f;
        for (int i = 0; i < a.length; i++) {
            total += a[i];
        }
        return total;
    }

    /** 下标和写入值在同一条回边前连续自增. */
    public static void fill(int[] a) {
        for (int i = 0, j = 2; i < a.length; i++, j++) {
            a[i] = j;
        }
    }

    /** 写入和跳过写入的路径共享下标更新点. */
    public static void clamp(int[] a) {
        for (int i = 0; i < a.length; i++) {
            if (a[i] < 0) {
                a[i] = 0;
            }
        }
    }

    /** 按行累加二维数组, 每行独立计算内层循环的上界. */
    public static int sumNested(int[][] a) {
        int total = 0;
        for (int i = 0; i < a.length; i++) {
            for (int j = 0; j < a[i].length; j++) {
                total += a[i][j];
            }
        }
        return total;
    }

    /** 两个分支分别更新局部值, 汇合后只写回一次. */
    public static void adjust(int[] a) {
        for (int i = 0; i < a.length; i++) {
            int value = a[i];
            if (value >= 0) {
                value++;
            } else {
                value--;
            }
            a[i] = value;
        }
    }
}
