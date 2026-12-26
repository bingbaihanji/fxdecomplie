package com.bingbaihanji.soka.service.search;

import com.bingbaihanji.soka.model.search.UsageResult.Member;
import com.bingbaihanji.soka.model.search.UsageResult.Site;
import com.bingbaihanji.soka.model.workspace.ClassIndexEntry;
import com.bingbaihanji.soka.model.search.UsageResult;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver.Symbol;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
        for (ClassIndexEntry cls : index.classes()) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            scanClass(cls, target, results, index);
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

    // 一次 ASM 扫描同时收集声明和指令, 不按行号合并不同的调用点.
    private static void scanClass(ClassIndexEntry cls, Target target, List<UsageResult> results, WorkspaceIndex index) {
        byte[] bytes = cls.readBytes();
        if (bytes == null) {
            return;
        }
        try {
            var reader = new ClassReader(bytes);
            String owner = reader.getClassName();
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                // 无行号的签名引用直接定位声明.
                private void header(String name, String desc, UsageResult.UsageType kind, String text) {
                    var site = new Site(new Member(owner, name, desc), null, 0, 0, 0);
                    results.add(new UsageResult(cls.fullPath(), 1, kind, text, site));
                }

                @Override
                public void visit(int version, int access, String name, String signature,
                                  String superName, String[] interfaces) {
                    if (matchesClass(target, superName)) {
                        header("", "", UsageResult.UsageType.CLASS_REFERENCE, "extends " + superName);
                    }
                    for (String iface : interfaces) {
                        if (matchesClass(target, iface)) {
                            String keyword = (access & Opcodes.ACC_INTERFACE) != 0 ? "extends " : "implements ";
                            header("", "", UsageResult.UsageType.CLASS_REFERENCE, keyword + iface);
                        }
                    }
                }

                @Override
                public FieldVisitor visitField(int access, String name, String desc, String signature, Object value) {
                    if (matchesDescriptor(target, desc)) {
                        header(name, desc, UsageResult.UsageType.FIELD_ACCESS, "field " + name + " " + desc);
                    }
                    return null;
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String desc,
                                                 String signature, String[] exceptions) {
                    if (matchesDescriptor(target, desc)) {
                        header(name, desc, UsageResult.UsageType.METHOD_CALL, "method " + name + desc);
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        private final Member caller = new Member(owner, name, desc);
                        private final int first = results.size();
                        private final HashMap<Member, Integer> counts = new HashMap<>();
                        private int line;

                        @Override
                        public void visitLineNumber(int number, org.objectweb.asm.Label start) {
                            line = number;
                        }

                        // 引用可见的继承成员时, 常量池中的接收类型并不一定声明了成员.
                        private void record(String receiver, String member, String descriptor,
                                            UsageResult.UsageType kind, String instruction) {
                            if (target.memberPart() != null && (!target.memberPart().equals(member)
                                    || target.descriptor() != null && !target.descriptor().equals(descriptor))) {
                                return;
                            }
                            if (target.memberPart() == null && !target.matchesOwner(receiver)) {
                                return;
                            }
                            String declaration = receiver;
                            if (!member.isEmpty() && !member.startsWith("<")) {
                                declaration = declaringOwner(index, receiver, member, descriptor);
                            }
                            if (!target.matchesOwner(receiver)
                                    && (target.memberPart() == null || !target.matchesOwner(declaration))) {
                                return;
                            }
                            // 只为真正命中的指令拼接显示文本, 避免扫描大型归档时逐条分配字符串.
                            String text = instruction;
                            if (!member.isEmpty()) {
                                String separator = descriptor.startsWith("(") ? "" : " ";
                                text += " " + receiver + "." + member + separator + descriptor;
                            }
                            var ref = new Member(declaration, member, descriptor);
                            var site = new Site(caller, ref, line, counts.merge(ref, 1, Integer::sum) - 1, 0);
                            results.add(new UsageResult(cls.fullPath(), line, kind, text, site));
                        }

                        @Override
                        public void visitEnd() {
                            // 记录总数用于检测反编译器折叠或展开表达式, 避免序号错位.
                            for (int i = first; i < results.size(); i++) {
                                var hit = results.get(i);
                                var site = hit.site();
                                int count = counts.get(site.reference());
                                var completed = new Site(caller, site.reference(), site.bytecodeLine(),
                                        site.occurrence(), count);
                                results.set(i, new UsageResult(hit.sourcePath(), hit.lineNumber(), hit.type(),
                                        hit.displayText(), completed));
                            }
                        }

                        @Override
                        public void visitTypeInsn(int opcode, String type) {
                            String element = type.startsWith("[") ? elementInternalName(Type.getType(type)) : type;
                            if (matchesClass(target, element)) {
                                record(element, "", "", UsageResult.UsageType.CLASS_REFERENCE,
                                        opcodeName(opcode) + " " + type);
                            }
                        }

                        @Override
                        public void visitFieldInsn(int opcode, String receiver, String field, String descriptor) {
                            record(receiver, field, descriptor, UsageResult.UsageType.FIELD_ACCESS,
                                    opcodeName(opcode));
                        }

                        @Override
                        public void visitMethodInsn(int opcode, String receiver, String method, String descriptor,
                                                    boolean isInterface) {
                            record(receiver, method, descriptor, UsageResult.UsageType.METHOD_CALL,
                                    opcodeName(opcode));
                        }

                        @Override
                        public void visitLdcInsn(Object value) {
                            if (value instanceof Type type) {
                                String element = elementInternalName(type);
                                if (matchesClass(target, element)) {
                                    record(element, "", "", UsageResult.UsageType.CLASS_REFERENCE, "class " + element);
                                }
                            } else if (value instanceof Handle handle) {
                                boolean field = handle.getTag() <= Opcodes.H_PUTSTATIC;
                                record(handle.getOwner(), handle.getName(), handle.getDesc(),
                                        field ? UsageResult.UsageType.FIELD_ACCESS : UsageResult.UsageType.METHOD_CALL,
                                        "handle");
                            }
                        }

                        @Override
                        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
                            visitLdcInsn(Type.getType(descriptor));
                        }

                        @Override
                        public void visitInvokeDynamicInsn(String method, String descriptor, Handle bootstrap,
                                                           Object... arguments) {
                            visitLdcInsn(bootstrap);
                            for (Object arg : arguments) {
                                visitLdcInsn(arg);
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_FRAMES);
        } catch (RuntimeException ex) {
            log.debug("ASM 扫描类体失败: {}", cls.fullPath(), ex);
        }
    }

    // 优先查找类链, 接口存在多个独立声明时保留原始 owner. 循环继承不能阻塞搜索.
    private static String declaringOwner(WorkspaceIndex index, String receiver, String name, String desc) {
        var visited = new HashSet<String>();
        var interfaces = new ArrayList<String>();
        var entry = index.findClass(receiver);
        while (entry != null && visited.add(entry.internalName())) {
            if (declares(entry, name, desc)) {
                return entry.internalName();
            }
            interfaces.addAll(entry.interfaces());
            entry = entry.superName() == null ? null : index.findClass(entry.superName());
        }
        String found = null;
        for (int i = 0; i < interfaces.size(); i++) {
            String iface = interfaces.get(i);
            if (!visited.add(iface)) {
                continue;
            }
            entry = index.findClass(iface);
            if (entry != null && declares(entry, name, desc)) {
                if (found != null) {
                    return receiver;
                }
                found = iface;
            } else if (entry != null) {
                interfaces.addAll(entry.interfaces());
            }
        }
        return found == null ? receiver : found;
    }

    // 字段隐藏与方法重载都按完整描述符判断.
    private static boolean declares(ClassIndexEntry entry, String name, String desc) {
        var members = desc.startsWith("(") ? entry.methods() : entry.fields();
        return members.stream().anyMatch(m -> name.equals(m.name()) && desc.equals(m.descriptor()));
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
