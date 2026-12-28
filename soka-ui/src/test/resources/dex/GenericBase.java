package example;

/** 泛型方法的实际声明类, E 和 F 按中间类的反向顺序绑定. */
public class GenericBase<E, F> {
    // 由测试填入非空值, 避免错误的读取方法也总是返回 null.
    public E value;

    /** 返回传入的元素, 不读取实例字段. */
    public E choose(E val) {
        return val;
    }

    /** 读取当前元素. */
    public E get() {
        return value;
    }

    /** 不同元数的重载在元素为空时采用备用值. */
    public E get(E val) {
        return value == null ? val : value;
    }

    /** 与字符串重载具有相同元数, 用于验证保守拒绝. */
    public E ambiguous(E val) {
        return val;
    }

    /** 具体参数重载返回字段, 与按元素类型传参的实现不同. */
    public E ambiguous(String val) {
        return value;
    }

    /** 以 Number 为擦除上界, 返回调用方传入的具体数字类型. */
    public static <N extends Number> N identity(N val) {
        return val;
    }
}
