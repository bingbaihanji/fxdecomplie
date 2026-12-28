/** 用调用前寄存器和多出口验证异常分派. */
public final class Guarded {
    /** 调用结果可能覆盖接收者所在的物理槽, 失败时仍需用原参数. */
    public static boolean enabled(Backend backend, boolean backup) {
        try {
            return backend.read();
        } catch (Exception unused) {
            backend.clear();
            return backup;
        }
    }

    /** 普通空结果与解析失败共享后续默认值计算, 只有异常路径会清理. */
    public static int number(Backend backend) {
        try {
            String value = backend.text(null);
            if (value != null) {
                return Integer.parseInt(value);
            }
        } catch (Exception unused) {
            backend.clear();
        }
        return backend.fallback();
    }

    /** 忽略一种异常, 其他运行时异常保留实参. */
    public static void close(Backend backend) {
        try {
            if (backend.read()) {
                backend.close();
            }
        } catch (IllegalArgumentException ignored) {
            // 该异常约定为幂等关闭.
        } catch (RuntimeException failure) {
            backend.report(failure);
        }
    }
}

/** 可抛异常的受控输入. */
class Backend {
    int mode;
    String trace = "";

    // 正常返回或抛出业务异常.
    boolean read() {
        trace += "read";
        if (mode == 2) {
            throw new IllegalArgumentException();
        }
        return mode > 0;
    }

    // 读取字符串并检查空参数.
    String text(String missing) {
        trace += "text";
        return mode == 0 ? missing : mode == 1 ? "123" : "bad";
    }

    // 清理动作失败不应再次进入同一处理器.
    void clear() {
        trace += "clear";
        if (mode == 3) {
            throw new IllegalStateException();
        }
    }

    // 标记默认值计算时机.
    int fallback() {
        trace += "fallback";
        return -1;
    }

    // 部分情况下抛出其他异常.
    void close() {
        trace += "close";
        if (mode == 3) {
            throw new IllegalStateException();
        }
    }

    // 记录异常类型.
    void report(Throwable failure) {
        trace += failure.getClass().getSimpleName();
    }
}
