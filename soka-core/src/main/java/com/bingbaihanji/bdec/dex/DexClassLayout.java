package com.bingbaihanji.bdec.dex;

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
    record Method(String key, int flags, int offset, MethodTypeDesc proto, DexCodeReader.Annotations annotations) {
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
            return found.layout().assemble(owner, new DexWorkspace(files, libraries));
        } catch (IllegalArgumentException | IndexOutOfBoundsException | BufferUnderflowException invalid) {
            return reject(Status.UNSUPPORTED_CLASS);
        }
    }

    private static Assessment reject(Status status) {
        return new Assessment(status, Optional.empty(), List.of());
    }

    // 方法片段先独立验证, 然后统一平移行号. 所有方法完整才发布, 不混拼另一条转换链的行号.
    private Assessment assemble(String owner, DexWorkspace workspace) {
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
            if (method.offset == 0) {
                String source = DexClassHeader.abstractMethod(owner, workspace, method, declaration.variables());
                text.append("\n    ").append(source).append(";\n");
                if (text.length() >= 1_048_576) {
                    return reject(Status.UNSUPPORTED_CLASS);
                }
                count += 2;
                rows.put(method.key, Map.of());
                structural.put(method.key, Set.of());
                continue;
            }
            var code = reader.apply(method);
            var result = DexFrontend.decodeMethod(code, owner, method.key, workspace);
            if (result.isEmpty()) {
                rejected.add(method.key);
                continue;
            }
            var fragment = result.get();
            if (!verifyFinalWrites(method, code, fragment, pendingFinals)) {
                return reject(Status.UNSUPPORTED_CLASS);
            }
            int base = ++count;
            var body = fragment.source().lines().toList();
            if (text.length() + fragment.source().length() + 4L * body.size() > 1_048_576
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
            var child = workspace.definition(nested).orElseThrow(IllegalArgumentException::new).layout();
            var member = child.header.member();
            if (member == null || !owner.equals(member.enclosing()) || !Modifier.isStatic(member.accessFlags())
                    || Modifier.isInterface(flags) && !Modifier.isPublic(member.accessFlags())) {
                return reject(Status.UNSUPPORTED_CLASS);
            }
            var result = child.assemble(nested, workspace);
            if (result.preview().isEmpty()) {
                return reject(result.status() == Status.CANCELLED ? Status.CANCELLED : Status.UNSUPPORTED_CLASS);
            }
            text.append('\n').append(result.preview().get().source().indent(4));
            if (text.length() >= 1_048_576) {
                return reject(Status.UNSUPPORTED_CLASS);
            }
        }
        header.verifyScope(text, declaration.variables());
        var candidate = new ClassPreview(text.append("}\n").toString(), rows, structural);
        return new Assessment(Status.CANDIDATE, Optional.of(candidate), List.of());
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
