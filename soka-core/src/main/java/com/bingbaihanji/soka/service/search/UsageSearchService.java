package com.bingbaihanji.soka.service.search;

import com.bingbaihanji.soka.bytecode.ClassFileMetadata;
import com.bingbaihanji.soka.bytecode.ClassFileParser;
import com.bingbaihanji.soka.model.workspace.ClassIndexEntry;
import com.bingbaihanji.soka.model.search.UsageResult;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver.Symbol;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 用法搜索服务 — 通过 ASM 扫描字节码操作数查找类/成员的引用位置
 *
 * <p>逐类扫描工作区索引中的所有 class 字节码,在以下位置匹配目标:
 * <ul>
 *   <li>类继承/实现关系(superName interfaces)</li>
 *   <li>字段访问指令(GETFIELD/PUTFIELD/GETSTATIC/PUTSTATIC)</li>
 *   <li>方法调用指令(INVOKEVIRTUAL/INVOKESPECIAL/INVOKESTATIC/INVOKEINTERFACE)</li>
 *   <li>类型操作指令(NEW/ANEWARRAY/CHECKCAST/INSTANCEOF)</li>
 *   <li>LDC 常量池中的 Type 引用</li>
 *   <li>invokedynamic 中的 Handle 参数</li>
 *   <li>字段/方法描述符中的对象类型引用</li>
 * </ul>
 *
 * <p>查询格式支持:
 * <ul>
 *   <li>全限定类名:{@code com.example.MyClass}</li>
 *   <li>简单类名:{@code MyClass}</li>
 *   <li>成员引用:{@code com.example.MyClass#methodName}</li>
 *   <li>内部类用 {@code $} 或 {@code .} 分隔均可</li>
 * </ul>
 *
 * @author bingbaihanji
 * @since 2026-06-18
 */
public final class UsageSearchService {

    private static final Logger log = LoggerFactory.getLogger(UsageSearchService.class);

    private UsageSearchService() {
        throw new AssertionError("utility class");
    }

    /**
     * 在工作区索引中搜索指定类/成员的全部引用位置
     *
     * @param index 工作区字节码索引
     * @param query 用户查询字符串,支持类名和 {@code 类名#成员名} 格式
     * @return 匹配的用法结果列表,未找到或查询无效时返回空列表
     */
    public static List<UsageResult> findUsages(WorkspaceIndex index, String query) {
        if (index == null || query == null || query.isBlank()) {
            return List.of();
        }
        Target target = Target.parse(query);
        if (!target.isValid()) {
            return List.of();
        }
        List<UsageResult> results = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (ClassIndexEntry cls : index.classes()) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            scanClass(cls, target, results, seen);
        }
        return results;
    }

    /** 一处调用指令或动态调用引用. line 为原始 LineNumberTable 的行号, 0 表示无调试信息. */
    public record CallSite(Symbol callee, String kind, int line) { }

    /** 按方法精确提取出站调用. 不推测虚调用的运行时接收者, 动态句柄单独标记. */
    public static List<CallSite> calls(byte[] bytes, Symbol caller) {
        ClassReader reader = new ClassReader(bytes);
        if (!caller.owner().equals(reader.getClassName())) {
            throw new IllegalArgumentException("调用方与 class 不匹配");
        }
        List<CallSite> sites = new ArrayList<>();
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                if (!caller.name().equals(name) || !caller.descriptor().equals(descriptor)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    private int line;

                    @Override
                    public void visitLineNumber(int number, org.objectweb.asm.Label start) {
                        line = number;
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method, String desc, boolean itf) {
                        sites.add(new CallSite(new Symbol(owner, method, desc), opcodeName(opcode), line));
                    }

                    @Override
                    public void visitInvokeDynamicInsn(String name, String desc, Handle bootstrap, Object... args) {
                        for (Object arg : args) {
                            if (arg instanceof Handle handle && handle.getTag() >= Opcodes.H_INVOKEVIRTUAL) {
                                Symbol callee = new Symbol(handle.getOwner(), handle.getName(), handle.getDesc());
                                sites.add(new CallSite(callee, "invokedynamic-handle", line));
                            }
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES);
        return List.copyOf(sites);
    }

    /**
     * 对单个类进行 ASM 字节码扫描,查找目标引用
     *
     * @param cls     工作区索引中的类条目
     * @param target  解析后的搜索目标(类名 + 可选成员名)
     * @param results 累积的匹配结果列表
     * @param seen    已见键集合,用于去重
     */
    private static void scanClass(ClassIndexEntry cls, Target target,
                                  List<UsageResult> results, Set<String> seen) {
        byte[] bytes = cls.readBytes();
        if (bytes == null) {
            return;
        }
        if (target.memberPart() == null) {
            addClassHeaderUsages(cls, target, results, seen, bytes);
        }
        try {
            ClassReader reader = new ClassReader(bytes);
            reader.accept(new ClassVisitor(Opcodes.ASM9) {

                @Override
                public void visit(int version, int access, String name, String signature,
                                  String superName, String[] interfaces) {
                    if (matchesClass(target, superName)) {
                        add(results, seen, cls.fullPath(), 1,
                                UsageResult.UsageType.CLASS_REFERENCE,
                                "extends " + superName);
                    }
                    if (interfaces != null) {
                        for (String iface : interfaces) {
                            if (matchesClass(target, iface)) {
                                add(results, seen, cls.fullPath(), 1,
                                        UsageResult.UsageType.CLASS_REFERENCE,
                                        "implements " + iface);
                            }
                        }
                    }
                    super.visit(version, access, name, signature, superName, interfaces);
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {

                        private int currentLine = 1;

                        @Override
                        public void visitLineNumber(int line, org.objectweb.asm.Label start) {
                            currentLine = Math.max(1, line);
                            super.visitLineNumber(line, start);
                        }

                        @Override
                        public void visitTypeInsn(int opcode, String type) {
                            if (matchesClass(target, type)) {
                                add(results, seen, cls.fullPath(), currentLine,
                                        UsageResult.UsageType.CLASS_REFERENCE,
                                        opcodeName(opcode) + " " + type);
                            }
                            super.visitTypeInsn(opcode, type);
                        }

                        @Override
                        public void visitFieldInsn(int opcode, String owner,
                                                   String name, String descriptor) {
                            if (matchesReference(target, owner, name, descriptor)) {
                                add(results, seen, cls.fullPath(), currentLine,
                                        UsageResult.UsageType.FIELD_ACCESS,
                                        opcodeName(opcode) + " " + owner + "." + name + " " + descriptor);
                            }
                            super.visitFieldInsn(opcode, owner, name, descriptor);
                        }

                        @Override
                        public void visitMethodInsn(int opcode, String owner,
                                                    String name, String descriptor,
                                                    boolean isInterface) {
                            if (matchesReference(target, owner, name, descriptor)) {
                                add(results, seen, cls.fullPath(), currentLine,
                                        UsageResult.UsageType.METHOD_CALL,
                                        opcodeName(opcode) + " " + owner + "." + name + descriptor);
                            }
                            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                        }

                        @Override
                        public void visitLdcInsn(Object value) {
                            if (value instanceof Type type) {
                                addIfTypeMatches(cls, target, results, seen, currentLine, type);
                            }
                            super.visitLdcInsn(value);
                        }

                        @Override
                        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
                            Type type = Type.getType(descriptor);
                            addIfTypeMatches(cls, target, results, seen, currentLine, type);
                            super.visitMultiANewArrayInsn(descriptor, numDimensions);
                        }

                        @Override
                        public void visitInvokeDynamicInsn(String name, String descriptor,
                                                           Handle bootstrapMethodHandle,
                                                           Object... bootstrapMethodArguments) {
                            scanHandle(cls, target, results, seen, currentLine,
                                    bootstrapMethodHandle);
                            for (Object arg : bootstrapMethodArguments) {
                                if (arg instanceof Handle handle) {
                                    scanHandle(cls, target, results, seen, currentLine, handle);
                                } else if (arg instanceof Type type) {
                                    addIfTypeMatches(cls, target, results, seen, currentLine, type);
                                }
                            }
                            super.visitInvokeDynamicInsn(name, descriptor,
                                    bootstrapMethodHandle, bootstrapMethodArguments);
                        }
                    };
                }
            }, ClassReader.SKIP_FRAMES);
        } catch (Exception e) {
            log.debug("ASM 扫描类体失败: {}", cls.fullPath(), e);
        }
    }

    /**
     * 扫描类文件头信息(超类 接口 字段/方法描述符),补充 ASM visitor 无法覆盖的引用
     *
     * @param cls     工作区索引中的类条目
     * @param target  解析后的搜索目标
     * @param results 累积的匹配结果列表
     * @param seen    已见键集合,用于去重
     * @param bytes   类文件的原始字节数组
     */
    private static void addClassHeaderUsages(ClassIndexEntry cls, Target target,
                                             List<UsageResult> results, Set<String> seen,
                                             byte[] bytes) {
        ClassFileParser.tryParse(bytes).ifPresent(metadata -> {
            if (matchesClass(target, metadata.superName())) {
                add(results, seen, cls.fullPath(), 1,
                        UsageResult.UsageType.CLASS_REFERENCE,
                        "extends " + metadata.superName());
            }
            for (String iface : metadata.interfaces()) {
                if (matchesClass(target, iface)) {
                    add(results, seen, cls.fullPath(), 1,
                            UsageResult.UsageType.CLASS_REFERENCE,
                            "implements " + iface);
                }
            }
            for (ClassFileMetadata.MemberInfo field : metadata.fields()) {
                if (matchesDescriptor(target, field.descriptor())) {
                    add(results, seen, cls.fullPath(), 1,
                            UsageResult.UsageType.FIELD_ACCESS,
                            "field " + field.name() + " " + field.descriptor());
                }
            }
            for (ClassFileMetadata.MemberInfo method : metadata.methods()) {
                if (matchesDescriptor(target, method.descriptor())) {
                    add(results, seen, cls.fullPath(), 1,
                            UsageResult.UsageType.METHOD_CALL,
                            "method " + method.name() + method.descriptor());
                }
            }
        });
    }

    /**
     * 扫描 invokedynamic 中的 Bootstrap Method Handle,检查其所有者类/成员是否匹配目标
     *
     * @param cls         当前扫描的类条目
     * @param target      解析后的搜索目标
     * @param results     累积的匹配结果列表
     * @param seen        已见键集合,用于去重
     * @param currentLine 当前字节码行号
     * @param handle      invokedynamic 的 Bootstrap Method Handle
     */
    private static void scanHandle(ClassIndexEntry cls, Target target,
                                   List<UsageResult> results, Set<String> seen,
                                   int currentLine, Handle handle) {
        if (handle == null) {
            return;
        }
        UsageResult.UsageType type = handle.getTag() >= Opcodes.H_GETFIELD
                && handle.getTag() <= Opcodes.H_PUTSTATIC
                ? UsageResult.UsageType.FIELD_ACCESS
                : UsageResult.UsageType.METHOD_CALL;
        if (matchesReference(target, handle.getOwner(), handle.getName(), handle.getDesc())) {
            add(results, seen, cls.fullPath(), currentLine, type,
                    "handle " + handle.getOwner() + "." + handle.getName()
                            + handle.getDesc());
        }
    }

    /**
     * 检查 ASM Type 是否匹配目标类,若匹配则添加到结果列表
     *
     * @param cls         当前扫描的类条目
     * @param target      解析后的搜索目标
     * @param results     累积的匹配结果列表
     * @param seen        已见键集合,用于去重
     * @param currentLine 当前字节码行号
     * @param type        ASM Type 实例(来自 LDC 或 multianewarray 指令)
     */
    private static void addIfTypeMatches(ClassIndexEntry cls, Target target,
                                         List<UsageResult> results, Set<String> seen,
                                         int currentLine, Type type) {
        String internalName = elementInternalName(type);
        if (matchesClass(target, internalName)) {
            add(results, seen, cls.fullPath(), currentLine,
                    UsageResult.UsageType.CLASS_REFERENCE,
                    "class " + internalName);
        }
    }

    /**
     * 从 ASM Type 中提取数组元素类型的内部名(internal name)
     * 例如 {@code String[][]} → {@code java/lang/String},非对象类型返回空字符串
     */
    private static String elementInternalName(Type type) {
        Type element = type;
        while (element != null && element.getSort() == Type.ARRAY) {
            element = element.getElementType();
        }
        return element != null && element.getSort() == Type.OBJECT
                ? element.getInternalName()
                : "";
    }

    // 只有类查询才匹配类型操作数, 成员查询不应收录同一类中的其他引用.
    private static boolean matchesClass(Target target, String owner) {
        return target.memberPart() == null && target.matchesOwner(owner);
    }

    // 普通调用, 字段指令和 invokedynamic 句柄统一使用完整的 JVM 身份.
    private static boolean matchesReference(Target target, String owner, String name, String descriptor) {
        return target.matchesOwner(owner) && (target.memberPart() == null
                || (target.memberPart().equals(name)
                && (target.descriptor() == null || target.descriptor().equals(descriptor))));
    }

    // 描述符中的对象类型由 L 和分号界定, 不对包名或类名做子串匹配.
    private static boolean matchesDescriptor(Target target, String descriptor) {
        if (target.memberPart() != null || descriptor == null) {
            return false;
        }
        int start = descriptor.indexOf('L');
        while (start >= 0) {
            int end = descriptor.indexOf(';', start);
            if (end < 0) {
                return false;
            }
            if (target.matchesOwner(descriptor.substring(start + 1, end))) {
                return true;
            }
            start = descriptor.indexOf('L', end + 1);
        }
        return false;
    }

    /**
     * 向结果列表中添加一条用法记录,自动去重
     *
     * @param results    累积的匹配结果列表
     * @param seen       已见键集合({@code path\nlineNumber\ntype\ntext} 格式)
     * @param sourcePath 源类全路径
     * @param lineNumber 行号
     * @param type       用法类型(类引用/字段访问/方法调用)
     * @param text       匹配文本描述
     */
    private static void add(List<UsageResult> results, Set<String> seen, String sourcePath,
                            int lineNumber, UsageResult.UsageType type, String text) {
        String key = sourcePath + '\n' + lineNumber + '\n' + type + '\n' + text;
        if (seen.add(key)) {
            results.add(new UsageResult(sourcePath, lineNumber, type, text));
        }
    }

    /** 将 ASM 操作码转为可读的 JVM 指令助记符 */
    private static String opcodeName(int opcode) {
        return switch (opcode) {
            case Opcodes.NEW -> "new";
            case Opcodes.ANEWARRAY -> "anewarray";
            case Opcodes.CHECKCAST -> "checkcast";
            case Opcodes.INSTANCEOF -> "instanceof";
            case Opcodes.GETFIELD -> "getfield";
            case Opcodes.PUTFIELD -> "putfield";
            case Opcodes.GETSTATIC -> "getstatic";
            case Opcodes.PUTSTATIC -> "putstatic";
            case Opcodes.INVOKEVIRTUAL -> "invokevirtual";
            case Opcodes.INVOKESPECIAL -> "invokespecial";
            case Opcodes.INVOKESTATIC -> "invokestatic";
            case Opcodes.INVOKEINTERFACE -> "invokeinterface";
            default -> "opcode-" + opcode;
        };
    }

    /** 区分大小写的类或成员查询. 方法支持 #name(I)V, 字段支持 #name:I. */
    private record Target(String classPart, String memberPart, String descriptor) {

        // 仅归一化类名, 保留描述符中的内部名以及成员名中的美元符号.
        private static Target parse(String query) {
            String text = query.strip();
            int hash = text.indexOf('#');
            String owner = (hash < 0 ? text : text.substring(0, hash)).strip()
                    .replaceFirst("\\.class$", "").replace('\\', '/').replace('.', '/');
            if (hash < 0) {
                return new Target(owner, null, null);
            }
            String member = text.substring(hash + 1).strip();
            int method = member.indexOf('(');
            int field = member.indexOf(':');
            if (method >= 0) {
                return new Target(owner, member.substring(0, method), member.substring(method));
            }
            if (field >= 0) {
                return new Target(owner, member.substring(0, field), member.substring(field + 1));
            }
            return new Target(owner, member, null);
        }

        // 全路径不退化为跨包简单名, 内部类允许 Java 点分形式.
        private boolean matchesOwner(String owner) {
            if (owner == null || owner.isEmpty()) {
                return false;
            }
            if (classPart.equals(owner) || classPart.equals(owner.replace('$', '/'))) {
                return true;
            }
            return classPart.indexOf('/') < 0 && (owner.endsWith("/" + classPart) || owner.endsWith("$" + classPart));
        }

        // 拒绝无所有者或空成员查询.
        private boolean isValid() {
            return !classPart.isBlank() && (memberPart == null || !memberPart.isBlank());
        }
    }
}
