package example;

/** 用 javac --release 17 -g 编译四个文件, 再用 D8 36.0.0 分别生成单类 DEX. */
public class InheritedClient {
    /** 两层替换后读取的元素类型应为 T, 而非第一个参数 String. */
    public static <T> T read(GenericChild<String, T> child) {
        return child.get();
    }

    /** 将客户端类型变量传给继承的实例方法. */
    public static <T> T choose(GenericChild<String, T> child, T val) {
        return child.choose(val);
    }

    /** 与无参读取同名, 按元数区分泛型声明. */
    public static <T> T fallback(GenericChild<String, T> child, T val) {
        return child.get(val);
    }

    /** 具体化为 String 后仍保留返回前的类型检查. */
    public static String text(GenericChild<Integer, String> child) {
        return child.get();
    }

    /** 只读取通配符的上界, 不向未知捕获类型写入. */
    public static Number number(GenericChild<String, ? extends Number> child) {
        return child.get();
    }

    /** 将继承读取的 Integer 传入具有 Number 上界的静态泛型方法. */
    public static Integer bounded(GenericChild<String, Integer> child) {
        return GenericBase.identity(child.get());
    }

    /** 同元数的重载可能改变源码分派, 不应生成调用预览. */
    public static <T> T ambiguous(GenericChild<String, T> child, T val) {
        return child.ambiguous(val);
    }
}
