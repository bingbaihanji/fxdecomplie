/** 每轮更新参数, 提前退出和正常回边都要执行清理. */
public class LoopExit {
    /** 清理观察成功后的新值或调用失败前的旧值. */
    public static int until(int x, int stop) {
        while (x > 0) {
            try {
                x = LoopProbe.step(x);
                if (x == stop) {
                    break;
                }
            } finally {
                LoopProbe.clean(x);
            }
        }
        return x;
    }

    /** 第二个动作失败时, 第一条赋值已生效. */
    public static int checked(int floor, int x) {
        while (x > floor) {
            try {
                x = LoopProbe.step(x);
                LoopProbe.check(x);
                if (x <= 0) {
                    break;
                }
            } finally {
                LoopProbe.clean(x);
            }
        }
        return x;
    }
}

/** 记录调用顺序, 在指定的值上注入不同类型的异常. */
class LoopProbe {
    // 调用轨迹和故障掩码由每次测试重置.
    static String trace = "";
    static int failures;

    // 允许先完成一次迭代再抛错.
    static int step(int x) {
        trace += "step(" + x + ")";
        if (x == 3 && (failures & 1) != 0) {
            throw new IllegalArgumentException();
        }
        return x - 1;
    }

    // 在参数写回后失败.
    static void check(int x) {
        trace += "check(" + x + ")";
        if (x == 2 && (failures & 2) != 0) {
            throw new IllegalStateException();
        }
    }

    // 清理异常应覆盖原异常或提前退出.
    static void clean(int x) {
        trace += "clean(" + x + ")";
        if (x == 3 && (failures & 4) != 0 || x == 2 && (failures & 8) != 0) {
            throw new UnsupportedOperationException();
        }
    }
}
