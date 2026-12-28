public class Recover {
    /** 捕获业务异常后返回恢复值, 两种出口都要清理. */
    public static int basic(int x) {
        try {
            return RecoverProbe.work(x);
        } catch (IllegalArgumentException e) {
            return RecoverProbe.recover(x);
        } finally {
            RecoverProbe.clean(x);
        }
    }

    /** 外层清理还要覆盖内层清理失败的路径. */
    public static int outer(int x) {
        try {
            try {
                return RecoverProbe.work(x);
            } catch (IllegalArgumentException e) {
                return RecoverProbe.recover(x);
            } finally {
                RecoverProbe.clean(x);
            }
        } finally {
            RecoverProbe.finish(x);
        }
    }

    /** 内层清理失败也可能触发外层恢复. */
    public static int inner(int x) {
        try {
            try {
                return RecoverProbe.work(x);
            } finally {
                RecoverProbe.clean(x);
            }
        } catch (IllegalArgumentException e) {
            return RecoverProbe.recover(x);
        } finally {
            RecoverProbe.finish(x);
        }
    }
}

/** 记录调用顺序并按位注入不同来源的异常. */
class RecoverProbe {
    // 当前调用轨迹.
    static String trace;
    // 各调用点的失败开关.
    static int failures;

    // 模拟成功, 可恢复异常或不匹配的异常.
    static int work(int x) {
        trace += "work(" + x + ")";
        if ((failures & 1) != 0) {
            throw new IllegalArgumentException("work");
        }
        if ((failures & 2) != 0) {
            throw new IllegalStateException("work");
        }
        return x + 10;
    }

    // 恢复失败不能再次进入同一个 catch.
    static int recover(int x) {
        trace += "recover(" + x + ")";
        if ((failures & 4) != 0) {
            throw new IllegalArgumentException("recover");
        }
        return x - 10;
    }

    // 用同类型异常区分清理调用所在的保护层.
    static void clean(int x) {
        trace += "clean(" + x + ")";
        if ((failures & 8) != 0) {
            throw new IllegalArgumentException("clean");
        }
    }

    // 最外层异常应替换所有未决异常.
    static void finish(int x) {
        trace += "finish(" + x + ")";
        if ((failures & 16) != 0) {
            throw new UnsupportedOperationException("finish");
        }
    }
}
