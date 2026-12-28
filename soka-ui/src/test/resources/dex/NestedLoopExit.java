/** 每轮先做内层清理, 再做外层清理. */
public class NestedLoopExit {
    /** 调用失败时两层都读旧值, 成功后都读新值. */
    public static int until(int x, int stop) {
        while (x > 0) {
            try {
                try {
                    x = NestedLoopProbe.step(x);
                    if (x == stop) {
                        break;
                    }
                } finally {
                    NestedLoopProbe.inner(x);
                }
            } finally {
                NestedLoopProbe.outer(x, stop);
            }
        }
        return x;
    }

    /** 第二次调用抛错时两层都应观察到已经写回的值. */
    public static int checked(int floor, int x) {
        while (x > floor) {
            try {
                try {
                    x = NestedLoopProbe.step(x);
                    NestedLoopProbe.check(x);
                    if (x <= 0) {
                        break;
                    }
                } finally {
                    NestedLoopProbe.inner(x);
                }
            } finally {
                NestedLoopProbe.outer(x, floor);
            }
        }
        return x;
    }
}

/** 分别记录调用和实参, 用不同异常标识最终传播的故障. */
class NestedLoopProbe {
    // 每次运行前重置轨迹.
    static String trace = "";
    // 各故障可同时触发.
    static int failures;

    // 在写回前失败.
    static int step(int x) {
        trace += "step(" + x + ")";
        if (x == 3 && (failures & 1) != 0) {
            throw new IllegalArgumentException();
        }
        return x - 1;
    }

    // 在写回后失败.
    static void check(int x) {
        trace += "check(" + x + ")";
        if (x == 2 && (failures & 2) != 0) {
            throw new IllegalStateException();
        }
    }

    // 内层异常会取代原故障, 但不能跳过外层.
    static void inner(int x) {
        trace += "inner(" + x + ")";
        if ((failures & 4) != 0) {
            throw new UnsupportedOperationException();
        }
    }

    // 额外读取不变的形参, 检查异常槽是否误覆盖它.
    static void outer(int x, int limit) {
        trace += "outer(" + x + "," + limit + ")";
        if ((failures & 8) != 0) {
            throw new ArithmeticException();
        }
    }
}
