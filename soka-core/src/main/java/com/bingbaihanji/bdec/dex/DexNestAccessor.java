package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.util.List;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 合成访问器只在源码层使用别名. 查询和指令定位仍使用原始名称与完整原型. */
final class DexNestAccessor {
    private static final String PREFIX = "-$$Nest$";

    private DexNestAccessor() {
        throw new AssertionError();
    }

    static boolean matches(String name) {
        if (!name.startsWith(PREFIX) || name.length() > 256) {
            return false;
        }
        String rest = name.substring(PREFIX.length());
        for (String kind : List.of("fget", "fput", "sfget", "sfput", "m", "sm")) {
            if (rest.startsWith(kind) && DexTypes.validName(rest.substring(kind.length()))) {
                return true;
            }
        }
        return false;
    }

    // 不把访问器内联为私有成员访问. 保留调用边界和原始求值次数, 拒绝已有的同名方法.
    static String alias(String owner, String name, String descriptor, int flags, List<DexCode.Method> methods) {
        // D8 也会把静态访问器标为桥接方法, 这不改变其分派方式.
        require(matches(name) && (flags & ~AccessFlags.ACC_BRIDGE) == (AccessFlags.ACC_STATIC | AccessFlags.ACC_SYNTHETIC));
        String alias = "access$" + name.substring(PREFIX.length());
        var target = new DexCode.Method(owner, name, descriptor, flags);
        require(methods.stream().filter(target::equals).count() == 1
                && methods.stream().noneMatch(method -> alias.equals(method.name())
                || name.equals(method.name()) && !method.equals(target)));
        return alias;
    }
}
