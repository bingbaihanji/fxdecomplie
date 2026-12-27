package com.bingbaihanji.bdec.type;

/** 单个类型位置的精确约束. 只判断证据是否一致, 不从消费端猜测更窄的类型. */
public final class TypeConstraints {
    /** 未收集证据, 已确定唯一类型, 或无法同时满足全部精确约束. */
    public enum State { UNKNOWN, EXACT, CONFLICT }

    // 尚未观察到类型时, 不能把 Object 当作默认的确定证据.
    private State state = State.UNKNOWN;
    // 仅在证据一致时保留类型, 包括其完整泛型实参.
    private JavaType type;

    /** 加入一条必要证据. 类型缺失或不一致时锁定冲突, 后续证据不能覆盖它. */
    public void requireExact(JavaType candidate) {
        if (state == State.CONFLICT) {
            return;
        }
        if (candidate == null || state == State.EXACT && !type.equals(candidate)) {
            state = State.CONFLICT;
            type = null;
        } else if (state == State.UNKNOWN) {
            state = State.EXACT;
            type = candidate;
        }
    }

    /** 区分尚无证据和证据冲突, 由调用方决定是否允许求公共上界. */
    public State state() {
        return state;
    }

    /** 仅允许在全部精确约束一致时取出类型. */
    public JavaType exactType() {
        if (state != State.EXACT) {
            throw new IllegalStateException("类型尚未确定: " + state);
        }
        return type;
    }

    /** 引用计算类型包括类, 数组和类型变量. */
    public static boolean isReference(JavaType type) {
        return type != null && switch (type.kind()) {
            case CLASS, ARRAY, TYPE_VARIABLE -> true;
            default -> false;
        };
    }

    /** 普通值只能证明不含嵌套实参的类类型. */
    public static boolean isPlainClass(JavaType type) {
        return type != null && type.kind() == TypeKind.CLASS && type.typeArguments().isEmpty();
    }

    /** 签名可证明嵌套实参, 但任一层都不能含通配符或未绑定类型变量. */
    public static boolean isConcreteClass(JavaType type) {
        return type != null && type.kind() == TypeKind.CLASS
                && type.typeArguments().stream().allMatch(TypeConstraints::isConcreteClass);
    }
}
