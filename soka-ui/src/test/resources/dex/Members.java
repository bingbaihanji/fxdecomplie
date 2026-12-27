// javac --release 17 -g:none Members.java, 然后用 d8 --release Members.class.
// 将 classes.dex 改名为 Members.dex, 测试时无需 Android SDK.
/** 实例字段和数组读取的直线 DEX 样本. */
public class Members {
    // 普通整数字段
    public int count;
    // 支持读取的整型数组
    public int[] items;
    // 两次读取不能合并或跨过数组访问
    public volatile int stamp;
    // 不支持的静态字段
    public static int shared;
    // 与 int[] 共用 aget 操作码的非整型数组
    public float[] samples;

    /** 读取实例字段. */
    public int read() {
        return count;
    }

    /** 读取数组长度. */
    public int length() {
        return items.length;
    }

    /** 按参数读取元素. */
    public int at(int i) {
        return items[i];
    }

    /** 计算下标后读取元素. */
    public int mapped(int i) {
        return items[i * 2 + 1];
    }

    /** 对同一字段的两次读取求和. */
    public int twice() {
        return count + count;
    }

    /** 在两次 volatile 读取之间访问数组, 最后才可能除零. */
    public int ordered(int i) {
        return stamp + items[i] + stamp / i;
    }

    /** 触发静态字段读取. */
    public int readStatic() {
        return shared;
    }

    /** 触发字段写入, 保持整数返回签名. */
    public int write(int value) {
        count = value;
        return value;
    }

    /** 仅按字段描述符区分不支持的数组, 不引入类型转换. */
    public int floatLength() {
        return samples.length;
    }

    /** 触发浮点数组元素读取. */
    public int floatAt(int i) {
        return (int) samples[i];
    }
}
