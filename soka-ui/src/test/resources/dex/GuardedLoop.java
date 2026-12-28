/** 异常保护的数组循环样本. 使用 javac --release 17 -g 和 D8 36.0.0 的 --debug 或 --release 生成. */
public final class GuardedLoop {
    // 访问失败时保留此前迭代的累加值.
    static int partial(int[] a, int limit) {
        int sum = 0;
        try {
            for (int i = 0; i < limit; i++) {
                sum += a[i];
            }
        } catch (RuntimeException e) {
            return sum;
        }
        return sum;
    }

    // 访问失败时丢弃累加值并返回传入的备用值.
    static int fallback(int[] a, int limit, int fallback) {
        int sum = 0;
        try {
            for (int i = 0; i < limit; i++) {
                sum += a[i];
            }
        } catch (RuntimeException e) {
            return fallback;
        }
        return sum;
    }

    // 找到首个负数就提前返回, 区分未找到和访问失败.
    static int first(int[] a, int limit) {
        try {
            for (int i = 0; i < limit; i++) {
                if (a[i] < 0) {
                    return i;
                }
            }
        } catch (RuntimeException e) {
            return -2;
        }
        return -1;
    }
}
