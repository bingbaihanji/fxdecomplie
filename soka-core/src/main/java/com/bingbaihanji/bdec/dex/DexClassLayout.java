package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;
import com.bingbaihanji.bdec.dex.DexFrontend.Assessment;
import com.bingbaihanji.bdec.dex.DexFrontend.ClassPreview;
import com.bingbaihanji.bdec.dex.DexFrontend.Status;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.nio.BufferUnderflowException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** 请求内的类声明快照. 按需读取各方法, 不缓存原始字节或已释放的工作区. */
record DexClassLayout(int flags, String parent, List<String> contracts, DexClassHeader header,
                      List<Field> fields, List<Method> methods,
                      Function<Method, DexCode> reader) {
    /** 非默认的编码值禁止再作为空白 final 写入, 默认占位则由实际写指令决定. */
    record Field(String name, String descriptor, int flags, String sourceType, String literal, boolean initialized) {}
    record Method(String key, int flags, int offset, MethodTypeDesc proto, DexAnnotationReader.Annotations annotations) {
        // 父类和接口共用同一组特殊原型, 不能随宿主运行时版本变化.
        private static final Set<String> OBJECT_METHODS = Set.of("getClass()", "hashCode()", "equals(Ljava/lang/Object;)",
                "clone()", "toString()", "notify()", "notifyAll()", "wait()", "wait(J)", "wait(JI)", "finalize()");

        // Java 重载键不含返回值. 无法证明对 Object 的覆盖是否合法时不发布继承声明.
        static String inheritedKey(String key) {
            String signature = key.substring(0, key.indexOf(')') + 1);
            DexChecks.require(!OBJECT_METHODS.contains(signature));
            return signature;
        }
    }

    // 先验证唯一声明, 再为整类共享解析上下文.
    static Assessment assess(List<byte[]> files, String owner, DexClassPath libraries) {
        boolean marker = owner != null && owner.endsWith("-IA");
        if (libraries == null || files == null || files.isEmpty() || files.size() > 64 || owner == null || owner.length() > 512
                || !DexTypes.validOwner(marker ? owner.substring(0, owner.length() - 3) : owner)
                || !owner.chars().allMatch(c -> c >= 32 && c < 127)) {
            return reject(Status.INVALID_INPUT);
        }
        if (!marker && owner.contains("$")) {
            return reject(Status.UNSUPPORTED_CLASS);
        }
        DexCodeReader.Definition found = null;
        try {
            for (var bytes : files) {
                if (Thread.currentThread().isInterrupted()) {
                    return reject(Status.CANCELLED);
                }
                var definition = DexCodeReader.locate(bytes, owner);
                if (definition.isPresent()) {
                    if (found != null) {
                        return reject(Status.DUPLICATE);
                    }
                    found = definition.get();
                    // 仅对已核验的空标记类区分不支持与非法输入, 原始查找键和方法入口均不变化.
                    if (marker && !found.isEmptyD8Marker()) {
                        return reject(Status.INVALID_INPUT);
                    }
                }
            }
        } catch (IllegalArgumentException | IndexOutOfBoundsException | BufferUnderflowException invalid) {
            return reject(Status.INVALID_INPUT);
        }
        if (found == null) {
            return reject(marker ? Status.INVALID_INPUT : Status.NOT_FOUND);
        }
        if (marker) {
            return reject(Status.UNSUPPORTED_CLASS);
        }
        try {
            var workspace = new DexWorkspace(files, libraries, owner, found);
            return workspace.analysis(owner).layout.assemble(owner, workspace, new HashSet<>(), 0);
        } catch (IllegalArgumentException | IndexOutOfBoundsException | BufferUnderflowException invalid) {
            return reject(Status.UNSUPPORTED_CLASS);
        }
    }

    private static Assessment reject(Status status) {
        var reason = Thread.currentThread().isInterrupted() ? Status.CANCELLED : status;
        return new Assessment(reason, Optional.empty(), List.of());
    }

    // 方法片段先独立验证, 然后统一平移行号. 所有方法完整才发布, 不混拼另一条转换链的行号.
    private Assessment assemble(String owner, DexWorkspace workspace, Set<String> visited, int depth) {
        // 整棵成员树共享数量预算. 不以重复出现的同名类补全不完整的声明链.
        DexChecks.require(depth <= 16 && visited.size() < 256 && visited.add(owner));
        DexChecks.require((depth == 0) == (header.member() == null));
        var analysis = workspace.analysis(owner);
        DexChecks.require(analysis.layout == this);
        var declaration = header.declaration(owner, workspace, this);
        var text = new StringBuilder(declaration.source());
        var pendingFinals = new HashSet<String>();
        for (var field : fields) {
            if (Modifier.isStatic(field.flags) && Modifier.isFinal(field.flags) && !field.initialized) {
                pendingFinals.add(field.name);
            }
        }
        // 先保留声明行数, 待全部写入证据核准后再决定零值是实际初值还是占位.
        int insertion = text.length();
        int count = (int) text.toString().lines().count() + fields.size();
        var rows = new HashMap<String, Map<Integer, Integer>>();
        var structural = new HashMap<String, Set<Integer>>();
        var rejected = new ArrayList<String>();
        for (var method : methods) {
            if (Thread.currentThread().isInterrupted()) {
                return reject(Status.CANCELLED);
            }
            if (DexConstructorBridge.hasMarker(method.key)) {
                // 即使没有调用点也须独立证明桥接体. 成员方法不登记到外围类的地址表.
                verifyConstructorBridge(owner, workspace, method);
                continue;
            }
            boolean accessor = DexNestAccessor.matches(method.key.substring(0, method.key.indexOf('(')));
            if (!accessor && DexCovariantBridge.bridge(method.flags)) {
                // 父类验证已逐条核对转发体, 地址在目标方法的声明行统一登记.
                continue;
            }
            if (method.offset == 0) {
                String source = DexClassHeader.abstractMethod(owner, workspace, method, declaration.scope());
                text.append("\n    ").append(source).append(";\n");
                if (text.length() >= 1_048_576) {
                    return reject(Status.UNSUPPORTED_CLASS);
                }
                count += 2;
                rows.put(method.key, Map.of());
                structural.put(method.key, Set.of());
                continue;
            }
            var decoded = analysis.body(method);
            var code = decoded.code;
            if (accessor) {
                workspace.verifyAccessorDeclaration(owner, method, code);
            }
            if (header.capturesOuter() && method.key.startsWith("<init>")) {
                DexChecks.require((code.units()[0] & 255) == 0x5b);
            }
            var result = decoded.preview();
            if (Thread.currentThread().isInterrupted()) {
                return reject(Status.CANCELLED);
            }
            if (result.isEmpty()) {
                rejected.add(method.key);
                continue;
            }
            var fragment = result.get();
            if (!verifyFinalWrites(method, code, fragment, pendingFinals)) {
                return reject(Status.UNSUPPORTED_CLASS);
            }
            int base = ++count;
            String bridge = declaration.bridges().get(method.key);
            if (bridge != null) {
                int declarationLine = base + 1;
                rows.put(bridge, Map.of(0, declarationLine, 3, declarationLine, 4, declarationLine));
                structural.put(bridge, Set.of(0, 3, 4));
            }
            // default 只属于接口上下文, 不改变单方法片段的原始地址或行数.
            boolean defaultMethod = Modifier.isInterface(flags) && !Modifier.isStatic(method.flags);
            String source = defaultMethod ? "default " + fragment.source() : fragment.source();
            var body = source.lines().toList();
            if (text.length() + source.length() + 4L * body.size() > 1_048_576
                    || fragment.lines().isEmpty() || fragment.lines().values().stream().anyMatch(n -> n < 1 || n > body.size())) {
                return reject(Status.UNSUPPORTED_CLASS);
            }
            text.append('\n');
            body.forEach(line -> text.append("    ").append(line).append('\n'));
            count += body.size();
            var shifted = new HashMap<Integer, Integer>();
            fragment.lines().forEach((pc, line) -> shifted.put(pc, base + line));
            rows.put(method.key, shifted);
            structural.put(method.key, fragment.structural());
        }
        if (!rejected.isEmpty()) {
            return new Assessment(Status.UNSUPPORTED_METHOD, Optional.empty(), rejected);
        }
        var declarations = new StringBuilder();
        for (var field : fields) {
            modifiers(declarations.append("    "), field.flags);
            String type = field.sourceType.isEmpty() ? workspace.type(field.descriptor, owner) : field.sourceType;
            declarations.append(type).append(' ').append(field.name);
            boolean blank = Modifier.isFinal(field.flags) && !field.initialized && !pendingFinals.contains(field.name);
            if (!blank && !field.literal.isEmpty()) {
                declarations.append(" = ").append(field.literal);
            } else if (!blank && Modifier.isFinal(field.flags)) {
                return reject(Status.UNSUPPORTED_CLASS);
            }
            declarations.append(";\n");
        }
        if (text.length() + declarations.length() >= 1_048_576) {
            return reject(Status.UNSUPPORTED_CLASS);
        }
        text.insert(insertion, declarations);
        // 成员的方法有自己的指令地址空间, 不能把它们混入外围类的同签名方法表.
        for (String nested : header.members()) {
            if (Thread.currentThread().isInterrupted()) {
                return reject(Status.CANCELLED);
            }
            var definition = workspace.definition(nested).orElseThrow(IllegalArgumentException::new);
            var member = definition.memberClass(nested).orElseThrow(IllegalArgumentException::new);
            if (!owner.equals(member.enclosing())
                    || Modifier.isInterface(flags) && (!Modifier.isPublic(member.accessFlags())
                    || !Modifier.isStatic(member.accessFlags()))) {
                return reject(Status.UNSUPPORTED_CLASS);
            }
            // 在递归前核对完整的外围名称链, 包括任意两层的同名冲突.
            workspace.type("L" + nested + ";", owner);
            String source;
            if ((member.accessFlags() & AccessFlags.ACC_ENUM) != 0) {
                // 枚举隐式成员不生成虚假的外围方法地址. 同样计入整棵声明树的预算.
                DexChecks.require(depth < 16 && visited.size() < 256 && visited.add(nested));
                source = workspace.enumSource(nested, member);
            } else {
                var result = workspace.analysis(nested).layout.assemble(nested, workspace, visited, depth + 1);
                if (result.preview().isEmpty()) {
                    return reject(result.status() == Status.CANCELLED ? Status.CANCELLED : Status.UNSUPPORTED_CLASS);
                }
                source = result.preview().get().source();
            }
            text.append('\n').append(source.indent(4));
            if (text.length() >= 1_048_576) {
                return reject(Status.UNSUPPORTED_CLASS);
            }
        }
        header.verifyScope(text, declaration.scope().names());
        var candidate = new ClassPreview(text.append("}\n").toString(), rows, structural);
        return Thread.currentThread().isInterrupted() ? reject(Status.CANCELLED)
                : new Assessment(Status.CANDIDATE, Optional.of(candidate), List.of());
    }

    // 仅消除静态成员的 D8 构造桥, 原始私有构造器仍须按普通声明完整发射.
    private void verifyConstructorBridge(String owner, DexWorkspace workspace, Method bridge) {
        var member = header.member();
        DexChecks.require(member != null && Modifier.isStatic(member.accessFlags()) && !Modifier.isInterface(flags)
                && bridge.flags == (DexMemberFlags.ACC_CONSTRUCTOR | AccessFlags.ACC_SYNTHETIC)
                && bridge.annotations.equals(DexAnnotationReader.Annotations.EMPTY));
        var definition = workspace.definition(owner).orElseThrow(IllegalArgumentException::new);
        var target = new DexCode.Method(owner, "<init>", bridge.proto.descriptorString(), -1);
        var delegate = workspace.bridgeDelegate(definition, target);
        DexChecks.require(methods.stream().anyMatch(m -> m.key.equals("<init>" + delegate.descriptor())
                && m.flags == delegate.accessFlags() && m.annotations.signature().isEmpty()));
    }

    // 方法层已核准直线初始化器. 只在已解码的指令起点核销本类声明, 不把操作数或载荷当成写入.
    private static boolean verifyFinalWrites(Method method, DexCode code, DexFrontend.Preview fragment,
                                             Set<String> pending) {
        short[] words = code.units();
        for (int pc : fragment.lines().keySet()) {
            int op = words[pc] & 0xff;
            var effect = DexEffects.of(op);
            if (!effect.fieldWrite() || !effect.initializesClass()) {
                continue;
            }
            var field = code.fields().get(Short.toUnsignedInt(words[pc + 1]));
            if (field == null || !field.isFinal()) {
                continue;
            }
            if (!method.key.equals("<clinit>()V") || fragment.structural().contains(pc)
                    || !field.isStatic() || field.encoded() || !pending.remove(field.name())) {
                return false;
            }
        }
        return true;
    }

    private static void modifiers(StringBuilder text, int flags) {
        if (flags != 0) {
            text.append(Modifier.toString(flags)).append(' ');
        }
    }
}
