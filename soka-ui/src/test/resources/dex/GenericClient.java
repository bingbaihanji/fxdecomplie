package example;

import java.util.List;

/** 跨 DEX 泛型调用样本. 用 javac --release 17 -g 编译, D8 36.0.0 分别处理两个 class. */
public final class GenericClient {
    /** 从接收者 GenericBox<T> 读取 T. */
    public static <T> T read(GenericBox<T> box) {
        return box.value();
    }

    /** 将客户端类型变量传给静态泛型方法. */
    public static <T> T identity(T t) {
        return GenericBox.identity(t);
    }

    /** 保留返回列表的元素类型. */
    public static <T> List<T> wrap(T t) {
        return GenericBox.wrap(t);
    }

    /** 从列表实参恢复泛型返回值. */
    public static <T> T first(List<T> xs) {
        return GenericBox.first(xs);
    }

    /** 将第一次调用的泛型结果作为第二次调用的参数. */
    public static <T> T chain(T x) {
        return GenericBox.first(GenericBox.wrap(x));
    }

    /** 将接收者类型参数具体化为 String, 返回前执行类型检查. */
    public static String text(GenericBox<String> box) {
        return box.value();
    }
}
