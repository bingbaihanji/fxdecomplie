package sample;

/** 在构造后安排回调, 调度时不得立即执行清理. */
public final class Deferred {
    /** 分配, 传参和捕获共享同一实例. */
    public static void schedule(String seed) {
        Port port = new Port(seed);
        port.send("start");
        Port.defer(17, new Runnable() {
            @Override
            public void run() {
                port.stop();
                port.send("end");
            }
        });
    }

    /** 保留方法级受检异常声明. */
    public static String read(java.io.BufferedReader input) throws java.io.IOException {
        return input.readLine();
    }
}

/** 验证回调未被提前求值. */
final class Port {
    static String trace;
    static Runnable pending;

    // 记录初始值.
    Port(String seed) {
        trace = seed;
    }

    // 记录调用顺序.
    void send(String message) {
        trace += message;
    }

    // 标记停止.
    void stop() {
        trace += "stop";
    }

    // 只保存回调, 不在调度时执行.
    static void defer(int id, Runnable callback) {
        trace += id;
        pending = callback;
    }
}
