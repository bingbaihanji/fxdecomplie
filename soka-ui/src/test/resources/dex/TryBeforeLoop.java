/** 模拟 AudioUtility 的首选采样率选择. javac --release 17 -g, D8 36.0.0 --min-api 21. */
public final class TryBeforeLoop {
    // 记录属性读取, 候选探测和缓存写入的实际顺序.
    public static final StringBuilder TRACE = new StringBuilder();

    // 属性缺失和格式错误分别触发空指针异常与数字格式异常.
    private static int readRate(String output) {
        TRACE.append("read;");
        return Integer.parseInt(output.trim());
    }

    // 用两个指定值模拟可用和权限被拒, 其他采样率均不可用.
    private static int probe(int rate, int yes, int blocked) {
        TRACE.append("probe:").append(rate).append(';');
        if (rate == yes) {
            return 1;
        }
        return rate == blocked ? -1 : 0;
    }

    // 用带值的写入记录代替 Android 端的缓存.
    private static void cache(int rate) {
        TRACE.append("cache:").append(rate).append(';');
    }

    /** 优先使用系统采样率, 权限被拒后仍可继续探测但不再缓存. */
    public static int getPreferredSampleRate(String output, int[] rates, int yes, int blocked) {
        boolean permissionBlocked = false;
        int preferred = 44100;
        try {
            int rate = readRate(output);
            int result = probe(rate, yes, blocked);
            if (result == 1) {
                cache(rate);
                return rate;
            }
            if (result == -1) {
                permissionBlocked = true;
            }
        } catch (NumberFormatException | NullPointerException ignored) {
            // 忽略系统属性异常, 和探测未命中时共用候选循环.
        }

        for (int rate : rates) {
            int result = probe(rate, yes, blocked);
            if (result == 1) {
                preferred = rate;
                break;
            }
            if (result == -1) {
                permissionBlocked = true;
            }
        }
        if (!permissionBlocked) {
            cache(preferred);
        }
        return preferred;
    }
}
