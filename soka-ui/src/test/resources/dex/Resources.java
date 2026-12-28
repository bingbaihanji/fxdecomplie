public class Resources {
    public static int pair(int x) {
        try (Handle first = new Handle(x); Handle second = new Handle(x)) {
            return second.run(x);
        }
    }
}

/** 为每次调用记录资源身份和操作顺序, 在指定步骤抛出带有独立消息的异常. */
class Handle implements AutoCloseable {
    // 包括失败步骤在内的调用轨迹.
    static String trace = "";
    // 低五位依次对应 open1, open2, run, close2, close1.
    private static int failures;
    // 两次构造的实参相同, 按构造顺序区分资源.
    private static int count;
    // 当前资源的序号.
    private final int id;

    // 每组输入都从第一个资源开始.
    static void reset(int mask) {
        trace = "";
        failures = mask;
        count = 0;
    }

    // 构造失败的资源不应收到 close 调用.
    Handle(int x) {
        id = ++count;
        trace += "open" + id + "(" + x + ")";
        failIf(id == 1 ? 1 : 2, "open" + id);
    }

    // 记录接收者和实参, 使返回值与原始参数不同.
    int run(int x) {
        trace += "run" + id + "(" + x + ")";
        failIf(4, "run");
        return x + id;
    }

    /** 按资源身份而非调用次序触发关闭失败. */
    @Override
    public void close() {
        trace += "close" + id + "()";
        failIf(id == 2 ? 8 : 16, "close" + id);
    }

    // 使用相同的异常类型, 通过消息区分主异常和各个被抑制的异常.
    private static void failIf(int bit, String message) {
        if ((failures & bit) != 0) {
            throw new IllegalStateException(message);
        }
    }
}
