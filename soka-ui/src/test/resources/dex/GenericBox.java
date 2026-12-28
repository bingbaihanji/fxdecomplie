package example;

import java.util.Collections;
import java.util.List;

/** 跨 DEX 泛型声明样本, 单独将 GenericBox.class 交给 D8. */
public final class GenericBox<E> {
    /** 返回类型取自接收者的类类型参数. */
    public E value() {
        return null;
    }

    /** 原样返回方法类型参数对应的实参. */
    public static <T> T identity(T t) {
        return t;
    }

    /** 将实参包装为单元素列表. */
    public static <T> List<T> wrap(T t) {
        return Collections.singletonList(t);
    }

    /** 从列表的类型实参推导首个元素的类型. */
    public static <T> T first(List<T> xs) {
        return xs.get(0);
    }
}
