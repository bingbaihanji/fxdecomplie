package sample;

/** 跨 DEX 引用, 仅将 Across.class 放入主 DEX. */
public final class Across {
    /** 保留父类参数对应的重载. */
    public static int viaBase(AcrossChild child) {
        return AcrossDeps.pick((AcrossBase) child);
    }

    /** 保留接口参数对应的重载. */
    public static int viaTag(AcrossChild child) {
        return AcrossDeps.pick((AcrossTag) child);
    }

    /** 通过子类读取父类声明的实例字段. */
    public static int readField(AcrossChild child) {
        return child.value;
    }

    /** 通过子类调用父类声明的普通实例方法. */
    public static int callMethod(AcrossChild child) {
        return child.next();
    }
}

/** 接口重载的目标类型. */
interface AcrossTag {
}

/** 为子类提供字段和普通方法. */
class AcrossBase {
    // 允许测试改变字段值以区分不同实例.
    int value;

    // 返回与字段读取不同的结果.
    int next() {
        return value + 1;
    }
}

/** 同时满足父类和接口参数的实际类型. */
final class AcrossChild extends AcrossBase implements AcrossTag {
}

/** 通过不同返回值检测复编时的重载选择. */
final class AcrossDeps {
    // 标记父类重载.
    static int pick(AcrossBase base) {
        return 11;
    }

    // 标记接口重载.
    static int pick(AcrossTag tag) {
        return 22;
    }

    // 丢失任一强转时会错误命中此重载.
    static int pick(AcrossChild child) {
        return -1;
    }
}
