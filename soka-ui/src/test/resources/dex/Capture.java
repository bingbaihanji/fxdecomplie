import java.util.Iterator;

/** 匿名类对外部局部变量的读取不能直接保留合成字段访问. */
public class Capture {
    public static Iterator<String> wrap(Iterator<String> inner) {
        return new Iterator<>() {
            public boolean hasNext() {
                return inner.hasNext();
            }

            public String next() {
                return inner.next();
            }
        };
    }
}
