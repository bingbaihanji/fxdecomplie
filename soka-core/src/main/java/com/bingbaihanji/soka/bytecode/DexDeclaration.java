package com.bingbaihanji.soka.bytecode;

import com.bingbaihanji.soka.model.android.DexClassInfo;
import com.googlecode.d2j.DexType;
import com.googlecode.d2j.node.DexAnnotationNode;
import com.googlecode.d2j.node.DexClassNode;
import com.googlecode.d2j.node.DexFileNode;
import com.googlecode.d2j.reader.DexFileReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.util.List;

/** 仅供 javac 读取的 DEX 声明, 不生成可执行代码. */
public final class DexDeclaration {
    // class 文件中的 UTF-8 常量长度由无符号 16 位字段表示.
    private static final int MAX_SIGNATURE_LENGTH = 65535;

    // 禁止实例化.
    private DexDeclaration() {
        throw new AssertionError();
    }

    /** 导航只需擦除后的声明, 不为此额外读取 DEX. */
    public static byte[] encode(DexClassInfo info) {
        return encode(info, null);
    }

    /** 复编时按需补全泛型和受检异常, 不解析依赖的方法体. */
    public static byte[] forCompilation(DexClassInfo info, byte[] dex) throws IOException {
        var reader = new DexFileReader(dex);
        String descriptor = "L" + info.internalName() + ";";
        int index = reader.getClassNames().indexOf(descriptor);
        if (index < 0) {
            throw new IOException("缺少 DEX 依赖声明: " + descriptor);
        }
        var file = new DexFileNode();
        reader.accept(file, index, DexFileReader.SKIP_CODE | DexFileReader.SKIP_DEBUG
                | DexFileReader.SKIP_FIELD_CONSTANT);
        var type = file.clzs.getFirst();
        if (!descriptor.equals(type.className) || info.fields().size() != (type.fields == null ? 0 : type.fields.size())
                || info.methods().size() != (type.methods == null ? 0 : type.methods.size())) {
            throw new IOException("DEX 依赖声明不一致: " + descriptor);
        }
        return encode(info, type);
    }

    // 两次读取使用同一个 DEX 的声明顺序, 不根据重载名称猜测泛型签名.
    private static byte[] encode(DexClassInfo info, DexClassNode type) {
        // DEX 特有的 constructor/declared-synchronized 标志不属于 JVM 的 u2 访问标志.
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_8, info.accessFlags() & 0xffff, info.internalName(),
                type == null ? null : signature(type.anns), info.superName(),
                info.interfaces().toArray(String[]::new));
        for (int i = 0; i < info.fields().size(); i++) {
            var field = info.fields().get(i);
            writer.visitField(info.fieldAccess().get(i) & 0xffff, field.name(),
                    field.descriptor(), type == null ? null : signature(type.fields.get(i).anns), null).visitEnd();
        }
        for (int i = 0; i < info.methods().size(); i++) {
            var method = info.methods().get(i);
            var annotations = type == null ? null : type.methods.get(i).anns;
            writer.visitMethod(info.methodAccess().get(i) & 0xffff, method.name(), method.descriptor(),
                    signature(annotations), exceptions(annotations)).visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    // DEX 将一个 JVM 签名分段保存, 不能只取首段或从擦除描述符重建.
    private static String signature(List<DexAnnotationNode> annotations) {
        Object[] parts = values(annotations, "Ldalvik/annotation/Signature;");
        if (parts == null) {
            return null;
        }
        var result = new StringBuilder();
        for (var part : parts) {
            if (!(part instanceof String text) || result.length() + text.length() > MAX_SIGNATURE_LENGTH) {
                throw new IllegalArgumentException("无效的 DEX 泛型签名");
            }
            result.append(text);
        }
        return result.toString();
    }

    // 保留受检异常, 防止 javac 忽略漏掉的捕获或抛出声明.
    private static String[] exceptions(List<DexAnnotationNode> annotations) {
        Object[] types = values(annotations, "Ldalvik/annotation/Throws;");
        if (types == null) {
            return null;
        }
        String[] result = new String[types.length];
        for (int i = 0; i < types.length; i++) {
            if (!(types[i] instanceof DexType type) || !type.desc.startsWith("L") || !type.desc.endsWith(";")) {
                throw new IllegalArgumentException("无效的 DEX 异常声明");
            }
            result[i] = type.desc.substring(1, type.desc.length() - 1);
        }
        return result;
    }

    // 只接受唯一的数组属性. 不对损坏的系统注解静默擦除类型信息.
    private static Object[] values(List<DexAnnotationNode> annotations, String name) {
        Object[] result = null;
        if (annotations != null) {
            for (var annotation : annotations) {
                if (!name.equals(annotation.type)) {
                    continue;
                }
                if (result != null || annotation.items.size() != 1 || !"value".equals(annotation.items.getFirst().name)
                        || !(annotation.items.getFirst().value instanceof Object[] parts)) {
                    throw new IllegalArgumentException("无效的 DEX 系统注解: " + name);
                }
                result = parts;
            }
        }
        return result;
    }
}
