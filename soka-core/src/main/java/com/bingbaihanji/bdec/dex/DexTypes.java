package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.type.TypeResolver;

import javax.lang.model.SourceVersion;

/** 元数据与寄存器解码共享的 Java 名称和描述符约束. 合法 DEX 类型不一定可在片段中表达. */
final class DexTypes {
    private DexTypes() {
        throw new AssertionError();
    }

    // 只使用 Android SDK 已核对的公开成员类型. 未证明的 $ 可能是顶层名称本身的一部分.
    static String sourceName(String owner) {
        if (owner.contains("$")) {
            return switch (owner) {
                case "android/content/SharedPreferences$Editor", "android/content/res/Resources$NotFoundException",
                        "android/content/pm/PackageManager$NameNotFoundException", "android/view/WindowManager$BadTokenException"
                        -> owner.replace('/', '.').replace('$', '.');
                default -> throw new IllegalArgumentException();
            };
        }
        return owner.replace('/', '.');
    }

    // 读取器当前只保留可打印 ASCII, 不能将未解码的 MUTF-8 当作 Java 字面量.
    static String quote(String value) {
        if (value == null || !value.chars().allMatch(c -> c >= 32 && c < 127)) {
            throw new IllegalArgumentException();
        }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    // 成员名必须能直接作为 Java 标识符, 不接受构造器和关键字.
    static boolean validName(String name) {
        return name != null && SourceVersion.isIdentifier(name) && !SourceVersion.isKeyword(name);
    }

    // 逐段检查内部名, 不能让原始的点号或受限类型名进入源码.
    static boolean validOwner(String owner) {
        if (owner == null || owner.indexOf('.') >= 0 || !SourceVersion.isName(owner.replace('/', '.'))) {
            return false;
        }
        return switch (owner.substring(owner.lastIndexOf('/') + 1)) {
            case "var", "yield", "record", "sealed", "permits" -> false;
            default -> true;
        };
    }

    // 解析非 void 类型, 只允许完整的基本类型, 对象内部名和最多 255 维数组.
    static boolean validType(String descriptor) {
        if (descriptor == null) {
            return false;
        }
        int start = 0;
        while (start < descriptor.length() && descriptor.charAt(start) == '[') {
            start++;
        }
        if (start > 255 || start == descriptor.length()) {
            return false;
        }
        if (start + 1 == descriptor.length()) {
            return "ZBCSIJFD".indexOf(descriptor.charAt(start)) >= 0;
        }
        return descriptor.charAt(start) == 'L' && descriptor.endsWith(";")
                && validOwner(descriptor.substring(start + 1, descriptor.length() - 1));
    }

    // 没有内部类声明信息时, 不把二进制名中的 $ 猜成嵌套类分隔符.
    static JavaType fieldType(String descriptor) {
        if (!validType(descriptor) || descriptor.indexOf('$') >= 0 || descriptor.startsWith("[[")) {
            return null;
        }
        return "IL[".indexOf(descriptor.charAt(0)) < 0 ? null : TypeResolver.parseFieldDescriptor(descriptor);
    }

    // 数组本身只占一字, 按总维数一次构造以免重复添加前缀.
    static JavaType invokeType(String descriptor) {
        if (!validType(descriptor) || descriptor.indexOf('$') >= 0) {
            return null;
        }
        int dimensions = 0;
        while (descriptor.charAt(dimensions) == '[') {
            dimensions++;
        }
        if (dimensions == 0 && "IFDJL".indexOf(descriptor.charAt(0)) < 0) {
            return null;
        }
        var element = TypeResolver.parseFieldDescriptor(descriptor.substring(dimensions));
        return dimensions == 0 ? element : JavaType.array(element, dimensions);
    }
}
