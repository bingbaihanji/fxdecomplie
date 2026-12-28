// javac --release 17 -g Protected.java, 再用 Android build-tools 36.0.0 D8 编译两个 class.
/** 构造失败, 共享处理器, 异常清理与同步测试样本. */
public class Protected {
    // 仅在测试副本中记录调用顺序.
    public static int trace;

    // 返回前总是释放成功构造的对象.
    public static int check(int a, int b, int c, int d) {
        try {
            int n = Probe.size(b, c, d);
            if (n > 0) {
                Probe resource = new Probe(a, b, c, d, n);
                try {
                    boolean ready = resource.state() == 1;
                    log(a, b, c, d, ready);
                    return ready ? 1 : 0;
                } finally {
                    close(resource);
                }
            }
            log(a, b, c, d, false);
            return 0;
        } catch (IllegalArgumentException ignored) {
            log(a, b, c, d, false);
            return 0;
        } catch (SecurityException ignored) {
            log(a, b, c, d, false);
            return -1;
        }
    }

    // 监视器内的异常必须释放同一把锁.
    public int locked(int a) {
        synchronized (this) {
            return 9 / a;
        }
    }

    // 未受保护的构造器也必须能合并.
    public static int create(int a) {
        return new Probe(a, a, a, a, a).state();
    }

    // 记录实参顺序, 在部分输入上模拟日志失败.
    private static void log(int a, int b, int c, int d, boolean ok) {
        trace = trace * 31 + a + b * 7 + c * 11 + d * 13 + (ok ? 5 : 3);
        if (a == 6 && ok) {
            throw new SecurityException();
        }
    }

    // 清理本身也可能失败.
    private static void close(Probe resource) {
        trace = trace * 31 + 7;
        if (resource.mode == 5) {
            throw new IllegalArgumentException();
        }
    }
}

/** 受控资源, 可观察分配后的读写顺序. */
class Probe {
    // 控制异常路径.
    final int mode;

    // 模拟构造时抛错.
    Probe(int a, int b, int c, int d, int n) {
        mode = a;
        Protected.trace = Protected.trace * 31 + n;
        if (a == 2) {
            throw new SecurityException();
        }
    }

    // 模拟分配前抛错.
    static int size(int b, int c, int d) {
        if (b < 0) {
            throw new IllegalArgumentException();
        }
        return b + c - d;
    }

    // 模拟资源首次读取时抛错.
    int state() {
        if (mode == 3) {
            throw new SecurityException();
        }
        if (mode == 4) {
            throw new IllegalStateException();
        }
        return mode == 0 ? 0 : 1;
    }
}
