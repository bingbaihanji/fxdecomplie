package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexMemberFlags.ACC_CONSTRUCTOR;
import static com.bingbaihanji.bdec.dex.DexMemberFlags.DIRECT_FLAGS;
import static com.bingbaihanji.bdec.dex.DexMemberFlags.NO_CODE;
import static com.bingbaihanji.bdec.dex.DexMemberFlags.VISIBILITY;
import static com.bingbaihanji.bdec.dex.DexMemberFlags.dispatch;
import static com.bingbaihanji.bdec.dex.DexMemberFlags.validMethodFlags;
import static com.bingbaihanji.bdec.dex.DexTables.MAX_MEMBER_NAME;
import static com.bingbaihanji.bdec.dex.DexTables.HEADER_SIZE;
import static com.bingbaihanji.bdec.dex.DexTables.MAX_ARGUMENT_WORDS;
import static com.bingbaihanji.bdec.dex.DexTables.ascii;
import static com.bingbaihanji.bdec.dex.DexChecks.require;
import static com.bingbaihanji.bdec.dex.DexTables.uleb;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;
import com.bingbaihanji.bdec.dex.DexAnnotationReader.Annotations;
import com.bingbaihanji.bdec.dex.DexAnnotationReader.Enclosure;

import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 从单个标准小端 DEX 中定位方法, 读取代码单元, 本类字段和调用引用. */
final class DexCodeReader {
    // 限制单次读取的代码单元数, 不按文件声明直接分配内存.
    private static final int MAX_UNITS = 16_384;
    // 五个隐式方法之外允许有限数量的自定义声明.
    private static final int MAX_ENUM_METHODS = 32;
    // 绝对偏移读取索引表, 相对读取字符串时不影响类数据游标.
    private final ByteBuffer dex;
    // 文件头和索引表只校验一次, 后续按需解析引用.
    private final DexTables tables;
    private final DexAnnotationReader annotationReader;
    private final DexReferenceReader referenceReader;

    /** 按内部类名和方法名加完整描述符查找, 未命中, 格式错误或暂不支持时返回空. */
    static Optional<DexCode> read(byte[] dex, String owner, String key) {
        if (dex == null || dex.length < HEADER_SIZE || owner == null || key == null
                || owner.isEmpty() || owner.length() > 65533 || key.length() > 65535
                || !ascii(owner) || !ascii(key)) {
            return Optional.empty();
        }
        int split = key.indexOf('(');
        if (split <= 0 || !DexTypes.validOwner(owner) || !DexTypes.validName(key.substring(0, split))
                && !DexNestAccessor.matches(key.substring(0, split)) && !key.startsWith("<init>(") && !key.equals("<clinit>()V")) {
            return Optional.empty();
        }
        try {
            // 先验证调用方的描述符, 再逐项比对文件中的类型, 不拼接不可信的长签名.
            String type = ClassDesc.ofInternalName(owner).descriptorString();
            MethodTypeDesc proto = MethodTypeDesc.ofDescriptor(key.substring(split));
            return new DexCodeReader(dex).find(type, key.substring(0, split), proto);
        } catch (IllegalArgumentException | IndexOutOfBoundsException | BufferUnderflowException invalid) {
            return Optional.empty();
        }
    }

    // 在解析类定义前限定文件的数据区和索引范围.
    private DexCodeReader(byte[] bytes) {
        dex = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        tables = new DexTables(dex);
        annotationReader = new DexAnnotationReader(dex, tables);
        referenceReader = new DexReferenceReader(dex, tables);
    }

    // 先按类定义定位 class_data_item, 不把其他类的方法引用当成实现.
    private Optional<DexCode> find(String owner, String name, MethodTypeDesc proto) {
        int match = classEntry(owner);
        return match < 0 ? Optional.empty() : findMethod(match, name, proto);
    }

    private int classEntry(String owner) {
        int match = -1;
        for (int i = 0; i < tables.classes.size(); i++) {
            if ((i & 255) == 0) {
                require(!Thread.currentThread().isInterrupted());
            }
            int entry = tables.classes.at(i);
            int ownerId = dex.getInt(entry);
            if (!tables.typeMatches(ownerId, owner)) {
                continue;
            }
            require(match == -1);
            match = entry;
        }
        return match;
    }

    // 多 DEX 必须先确定唯一定义, 不允许第一个成功的预览掩盖后面的重复定义.
    record Definition(DexCodeReader reader, int entry) {
        // 复用已验证的类位置, 只在此 DEX 中读取方法体.
        Optional<DexCode> read(String owner, String key) {
            return read(owner, key, new DexDiagnostic.Progress());
        }

        Optional<DexCode> read(String owner, String key, DexDiagnostic.Progress progress) {
            int split = key.indexOf('(');
            if (split <= 0 || !ascii(owner) || !ascii(key) || !DexTypes.validName(key.substring(0, split))
                    && !DexNestAccessor.matches(key.substring(0, split)) && !key.startsWith("<init>(") && !key.equals("<clinit>()V")) {
                progress.stage = DexDiagnostic.Reason.METHOD_NAME;
                return Optional.empty();
            }
            return reader.findMethod(entry, key.substring(0, split), MethodTypeDesc.ofDescriptor(key.substring(split)), progress);
        }

        // 单个定义只能独立给出一级公开静态成员名, 更深层的名称必须由工作区逐级证明.
        Optional<String> memberClassName(String owner) {
            int required = AccessFlags.ACC_PUBLIC | AccessFlags.ACC_STATIC;
            return memberClass(owner).filter(m -> (m.accessFlags() & required) == required
                    && !m.enclosing().contains("$")).map(m -> m.enclosing().replace('/', '.') + "." + m.simpleName());
        }

        // 保留注解中的真实外围类和成员标志, 不能用 class_def 的可见性替代.
        Optional<DexMemberClass> memberClass(String owner) {
            return enclosure(owner).map(Enclosure::member);
        }

        // 仅返回直接外围类的内部名. 匿名类的外围方法是否静态由工作区核对声明.
        Optional<String> enclosingOwner(String owner) {
            return enclosure(owner).filter(e -> e.member() == null
                    || (e.member().accessFlags() & AccessFlags.ACC_STATIC) == 0)
                    .map(e -> e.member() == null ? e.method().owner() : e.member().enclosing());
        }

        // 原始 method_id 不携带方法修饰符, 不能据此认定存在外围实例.
        Optional<DexCode.Method> enclosingMethod(String owner) {
            return enclosure(owner).map(Enclosure::method);
        }

        // 单方法模式允许放弃不支持的字段签名. 消除访问器时不能把这种情况当作普通字段.
        boolean hasFieldSignature(int fieldId, int fieldCount) {
            int directory = reader.dex.getInt(entry + 20);
            return reader.annotationReader.fieldSignatures(directory, fieldCount, false).containsKey(fieldId);
        }

        // 任一系统注解损坏都不能提供部分捕获证据.
        private Optional<Enclosure> enclosure(String owner) {
            try {
                return reader.annotationReader.enclosure(entry, owner);
            } catch (IllegalArgumentException | IndexOutOfBoundsException | BufferUnderflowException invalid) {
                return Optional.empty();
            }
        }

        // 只核验原始 class_def, 不把来源字符串或 synthetic 位单独当作 D8 空标记类的证明.
        boolean isEmptyD8Marker() {
            return plainD8Header() && reader.dex.getInt(entry + 24) == 0;
        }

        // 转发类与空标记共用头部约束. 有 class_data 时另行核验所有成员和目标方法体.
        boolean plainD8Header() {
            var dex = reader.dex;
            int flags = AccessFlags.ACC_PUBLIC | AccessFlags.ACC_FINAL | AccessFlags.ACC_SYNTHETIC;
            return dex.getInt(entry + 4) == flags
                    && reader.tables.typeMatches(dex.getInt(entry + 8), "Ljava/lang/Object;")
                    && dex.getInt(entry + 12) == 0
                    && reader.tables.stringMatches(dex.getInt(entry + 16), "D8$$SyntheticClass")
                    && dex.getInt(entry + 20) == 0 && dex.getInt(entry + 28) == 0;
        }

        // 只核对依赖类声明的成员目录, 不要求它的全部方法都能组装成源码.
        boolean declaresMember(String owner) {
            return reader.annotationReader.classHeader(entry).members().contains(owner);
        }

        // 无工作区的布局不能从单个文件推测跨 DEX 唯一性.
        DexClassLayout layout() {
            return reader.layout(entry, DexFieldSignature::parse);
        }

        // 只使用该声明所属工作区的元数和可见性证据.
        DexClassLayout layout(DexWorkspace workspace, String owner) {
            require(equals(workspace.definition(owner).orElseThrow(IllegalArgumentException::new)));
            return reader.layout(entry, DexFieldSignature.forClass(workspace, owner));
        }
    }

    static Optional<Definition> locate(byte[] bytes, String owner) {
        require(bytes != null && bytes.length >= HEADER_SIZE);
        var reader = new DexCodeReader(bytes);
        int entry = reader.classEntry("L" + owner + ";");
        return entry < 0 ? Optional.empty() : Optional.of(new Definition(reader, entry));
    }

    /** 只为实际查到的类型解码声明, 不读取无关方法体或把局部索引暴露给其他 DEX. */
    record Metadata(DexHierarchy.Node node, int singleField, List<Integer> methodIds, List<Integer> enumOffsets) {}

    // 父类型及接口使用内部名. class_data 的四组索引分别累加, 预算先于分配检查.
    Metadata metadata(int entry) {
        int ownerId = dex.getInt(entry);
        String owner = tables.classOwner(ownerId);
        int flags = dex.getInt(entry + 4);
        int parentId = dex.getInt(entry + 8);
        String parent = parentId == -1 ? null : tables.classOwner(parentId);
        var interfaces = interfaceNames(entry);
        var members = new ArrayList<DexHierarchy.Member>();
        var calls = new ArrayList<DexCode.Method>();
        // 注解目录按本文件的 method_id 寻址, 不能用调用方 DEX 的索引或声明序号代替.
        var methodIds = new ArrayList<Integer>();
        // 仅为符合预算的枚举保留方法位置. 其他声明不持有任何方法体或额外索引.
        var offsets = new ArrayList<Integer>();
        int single = -1;
        int data = dex.getInt(entry + 24);
        if (data != 0) {
            tables.checkData(data, 4);
            var cursor = dex.duplicate().position(data);
            int statics = uleb(cursor);
            int instances = uleb(cursor);
            int direct = uleb(cursor);
            int virtual = uleb(cursor);
            require(statics <= 4096 - instances && direct <= 4096 - virtual);
            int id = 0;
            int textBudget = 262144;
            var fieldReader = fields(entry);
            for (int i = 0; i < statics + instances; i++) {
                id = tables.fields.nextIndex(cursor, id, i == 0 || i == statics);
                var member = fieldReader.member(cursor, id, owner, i < statics);
                textBudget -= member.name().length() + member.descriptor().length();
                require(textBudget >= 0);
                members.add(member);
            }
            single = statics == 0 && instances == 1 ? id : -1;
            for (int i = 0; i < direct + virtual; i++) {
                id = tables.methods.nextIndex(cursor, id, i == 0 || i == direct);
                int ref = tables.methods.at(id);
                int access = uleb(cursor);
                int code = uleb(cursor);
                require(dex.getChar(ref) == ownerId && (code == 0) == ((access & NO_CODE) != 0));
                require((i < direct) == ((access & DIRECT_FLAGS) != 0));
                String name = tables.memberText(dex.getInt(ref + 4), MAX_MEMBER_NAME);
                String descriptor = declaredDescriptor(ref, name, access);
                require(!name.isEmpty() && ((access & ACC_CONSTRUCTOR) != 0 || validMethodFlags(access)));
                textBudget -= name.length() + descriptor.length();
                require(textBudget >= 0);
                calls.add(new DexCode.Method(owner, name, descriptor, access));
                methodIds.add(id);
                if ((flags & AccessFlags.ACC_ENUM) != 0 && enumMethodCount(direct + virtual)) {
                    offsets.add(code);
                }
            }
        }
        var node = new DexHierarchy.Node(flags, parent, interfaces, calls, members);
        return new Metadata(node, single, List.copyOf(methodIds), List.copyOf(offsets));
    }

    // 两条声明读取路径只为合成构造器保留末尾标记, 不能据此直接发布或隐藏方法.
    private String declaredDescriptor(int method, String name, int access) {
        boolean syntheticInit = name.equals("<init>") && DexConstructorPairs.validFlags(access)
                && (access & AccessFlags.ACC_SYNTHETIC) != 0;
        return tables.referenceDescriptor(dex.getChar(method + 2), syntheticInit);
    }

    // 收集和消费方法偏移共用同一预算, 不保留不完整的方法表.
    private static boolean enumMethodCount(int count) {
        return count >= 5 && count <= MAX_ENUM_METHODS;
    }

    // 普通反编译入口仍拒绝直接发布枚举的隐式方法. 这里保留原始引用供整体验证.
    Map<String, DexCode> enumBodies(int entry, Metadata metadata) {
        var node = metadata.node();
        var methods = node.methods();
        var offsets = metadata.enumOffsets();
        String owner = tables.classOwner(dex.getInt(entry));
        require((node.flags() & AccessFlags.ACC_ENUM) != 0 && "java/lang/Enum".equals(node.parent())
                && node.interfaces().isEmpty() && enumMethodCount(methods.size()) && offsets.size() == methods.size()
                && dex.getInt(entry + 28) == 0 && new HashSet<>(offsets).size() == offsets.size());
        var declarations = new HashMap<Integer, Integer>();
        var header = annotationReader.classHeader(entry);
        int directory = dex.getInt(entry + 20);
        require(header.member() != null && header.member().matches(owner, node.flags()) && header.members().isEmpty()
                && header.signature().equals("Ljava/lang/Enum<L" + owner + ";>;")
                && dex.getInt(directory + 4) == 0);
        var annotations = annotationReader.declaredAnnotations(directory, methods.size(), header);
        for (int i = 0; i < methods.size(); i++) {
            require(declarations.put(metadata.methodIds().get(i), methods.get(i).accessFlags()) == null);
        }
        var bodies = new HashMap<String, DexCode>();
        for (int i = 0; i < methods.size(); i++) {
            var method = methods.get(i);
            int offset = offsets.get(i);
            tables.checkData(offset, 16);
            require(offset > 0 && offset % 4 == 0 && dex.getInt(offset + 12) <= 512);
            var annotation = annotations.remove(metadata.methodIds().get(i));
            var code = readCode(offset, method.accessFlags(), MethodTypeDesc.ofDescriptor(method.descriptor()),
                    Map.of(), entry, declarations, annotation == null ? Annotations.EMPTY : annotation);
            require(bodies.put(method.name() + method.descriptor(), code) == null);
        }
        require(annotations.isEmpty());
        return Map.copyOf(bodies);
    }

    // 单方法和工作区查询沿用同一份类签名规则.
    String classSignature(int entry) {
        return annotationReader.classSignature(entry);
    }

    // 重载已按接收者路径核准. 用完整声明定位本 DEX 的 method_id, 不使用调用点索引或声明序号.
    String methodSignature(int entry, Metadata metadata, DexCode.Method method, int op) {
        boolean iface = (metadata.node().flags() & AccessFlags.ACC_INTERFACE) != 0;
        if (iface) {
            require((method.accessFlags() & VISIBILITY) == AccessFlags.ACC_PUBLIC);
        }
        int expected = dispatch(method.accessFlags(), iface);
        require(op == expected || op == expected + 6);
        var declaration = methodAnnotations(entry, metadata, method);
        String signature = declaration.signature();
        require(!signature.isEmpty() && declaration.exceptions().isEmpty() && signature.indexOf('^') < 0);
        return signature;
    }

    // 用实际声明所在文件的索引查找异常和签名, 不要求被调方法本身也能还原.
    Annotations methodAnnotations(int entry, Metadata metadata, DexCode.Method method) {
        int index = metadata.node().methods().indexOf(method);
        require(index >= 0);
        int selected = metadata.methodIds().get(index);
        return annotationReader.methodAnnotations(dex.getInt(entry + 20), selected);
    }

    // 仅在该类唯一定义所属的字节缓冲区中定位回调.
    DexCode callback(int entry, String name, String descriptor) {
        return findMethod(entry, name, MethodTypeDesc.ofDescriptor(descriptor)).orElseThrow(IllegalArgumentException::new);
    }

    // 声明和整类预览共用同一份接口顺序及去重规则.
    private List<String> interfaceNames(int entry) {
        int list = dex.getInt(entry + 12);
        int count = tables.parameterCount(list);
        require(count <= 256);
        var interfaces = new LinkedHashSet<String>();
        for (int i = 0; i < count; i++) {
            require(interfaces.add(tables.classOwner(dex.getChar(list + 4 + 2 * i))));
        }
        return List.copyOf(interfaces);
    }

    // 仅接纳没有额外声明元数据的接口. 继承边由契约校验器逐层核准.
    DexHierarchy.Node plainInterface(int entry) {
        require(dex.getInt(entry + 20) == 0 && dex.getInt(entry + 28) == 0);
        var node = metadata(entry).node();
        require((node.flags() & ~AccessFlags.ACC_PUBLIC) == (AccessFlags.ACC_INTERFACE | AccessFlags.ACC_ABSTRACT)
                && "java/lang/Object".equals(node.parent()) && node.fields().isEmpty());
        return node;
    }

    // 严格类模式: 依赖尚未完整表达的元数据时不构造残缺类壳. 只扫描一次声明表.
    private DexClassLayout layout(int entry, DexFieldSignature.Resolver resolver) {
        int flags = dex.getInt(entry + 4);
        require(DexMemberClass.validClassFlags(flags) || DexInterfaceDeclaration.annotation(flags));
        boolean iface = (flags & AccessFlags.ACC_INTERFACE) != 0;
        String parent = tables.classOwner(dex.getInt(entry + 8));
        require(!iface || parent.equals("java/lang/Object"));
        var contracts = interfaceNames(entry);
        var header = annotationReader.classHeader(entry);
        int owner = dex.getInt(entry);
        int offset = dex.getInt(entry + 24);
        if (offset != 0) {
            tables.checkData(offset, 4);
        }
        var cursor = dex.duplicate().position(offset);
        int statics = offset == 0 ? 0 : uleb(cursor);
        int instances = offset == 0 ? 0 : uleb(cursor);
        int direct = offset == 0 ? 0 : uleb(cursor);
        int virtual = offset == 0 ? 0 : uleb(cursor);
        require(statics <= 128 - instances && direct <= 128 - virtual);
        require(iface ? statics + instances == 0 && dex.getInt(entry + 28) == 0 : direct > 0);
        var annotations = annotationReader.declaredAnnotations(dex.getInt(entry + 20), direct + virtual, header);
        var declared = fields(entry).read(cursor, statics, instances, true, resolver);
        // 仅非静态成员允许隐藏一个合成外围字段. 随后每个构造器都必须证明它的真实保存指令.
        require(declared.byId().size() + (header.capturesOuter() ? 1 : 0) == statics + instances);
        var declarations = new HashMap<Integer, Integer>();
        var pending = new ArrayList<DexClassLayout.Method>();
        var signatures = new LinkedHashSet<String>();
        var bridges = new HashSet<String>();
        boolean constructor = false;
        int index = 0;
        int budget = 65536;
        for (int i = 0; i < direct + virtual; i++) {
            index = tables.methods.nextIndex(cursor, index, i == 0 || i == direct);
            int method = tables.methods.at(index);
            int access = uleb(cursor);
            int code = uleb(cursor);
            require(index <= 0xffff && declarations.put(index, access) == null && dex.getChar(method) == owner);
            require((i < direct) == ((access & DIRECT_FLAGS) != 0));
            if (code == 0) {
                require((flags & AccessFlags.ACC_ABSTRACT) != 0 && (access & NO_CODE) == AccessFlags.ACC_ABSTRACT);
                int declaration = access & ~AccessFlags.ACC_VARARGS;
                require((declaration & ~(AccessFlags.ACC_ABSTRACT | AccessFlags.ACC_PUBLIC
                        | AccessFlags.ACC_PROTECTED)) == 0);
                require(!iface || declaration == (AccessFlags.ACC_PUBLIC | AccessFlags.ACC_ABSTRACT));
            } else {
                require((access & NO_CODE) == 0);
                if (iface) {
                    DexInterfaceDeclaration.verifyBody(access, contracts);
                }
                tables.checkData(code, 16);
                int size = dex.getInt(code + 12);
                require(code % 4 == 0 && size > 0 && size <= budget);
                budget -= size;
            }
            String name = tables.memberText(dex.getInt(method + 4), MAX_MEMBER_NAME);
            String descriptor = declaredDescriptor(method, name, access);
            boolean accessor = DexNestAccessor.matches(name);
            if (accessor) {
                // 访问器不是实例协变桥. 保留原始方法键和代码项, 组装时还须核验私有目标及整个转发体.
                require(!iface && DexNestAccessor.validHost(parent, header, contracts) && DexNestAccessor.validFlags(access));
            } else if (name.equals("<init>")) {
                require(DexConstructorPairs.validFlags(access) && descriptor.endsWith(")V"));
                constructor = true;
            } else if (name.equals("<clinit>")) {
                require(access == (ACC_CONSTRUCTOR | AccessFlags.ACC_STATIC) && descriptor.equals("()V"));
            } else {
                require(DexTypes.validName(name) && validMethodFlags(access));
            }
            // Java 不允许仅靠返回类型重载, 也不能在生成时覆盖已有位置表.
            String key = name + descriptor.substring(0, descriptor.indexOf(')') + 1);
            if (iface && code != 0) {
                DexClassLayout.Method.inheritedKey(key);
            }
            if (!accessor && DexCovariantBridge.bridge(access)) {
                require(!iface && (!parent.equals("java/lang/Object") || DexParcelableCreator.matches(contracts, header))
                        && bridges.add(key));
            } else {
                require(signatures.add(key));
            }
            var metadata = annotations.remove(index);
            require(metadata == null || !name.equals("<clinit>"));
            if (metadata != null && metadata.bridgeParameter()) {
                require(DexCovariantBridge.bridge(access) && DexParcelableCreator.matches(contracts, header));
            }
            pending.add(new DexClassLayout.Method(name + descriptor, access, code,
                    MethodTypeDesc.ofDescriptor(descriptor), metadata == null ? Annotations.EMPTY : metadata));
        }
        require(constructor != iface && annotations.isEmpty() && signatures.containsAll(bridges));
        return new DexClassLayout(flags, parent, contracts, header, declared.members(), List.copyOf(pending),
                method -> readCode(method.offset(), method.flags(), method.proto(), declared.byId(), entry, declarations,
                        method.annotations()));
    }

    // 只从唯一匹配类的声明方法中选择实现, 不接受静态标记与方法分组冲突的定义.
    private Optional<DexCode> findMethod(int classEntry, String name, MethodTypeDesc proto) {
        return findMethod(classEntry, name, proto, new DexDiagnostic.Progress());
    }

    private Optional<DexCode> findMethod(int classEntry, String name, MethodTypeDesc proto, DexDiagnostic.Progress progress) {
        int ownerId = dex.getInt(classEntry);
        // 成员枚举的值工厂并不总带 synthetic 标志, 不能按普通成员发布. 注解损坏也不能绕过.
        if ((dex.getInt(classEntry + 4) & AccessFlags.ACC_ENUM) != 0) {
            require(!tables.classOwner(ownerId).contains("$"));
        }
        int offset = dex.getInt(classEntry + 24);
        if (offset == 0) {
            return Optional.empty();
        }
        tables.checkData(offset, 4);
        ByteBuffer cursor = dex.duplicate().position(offset);
        int statics = uleb(cursor);
        int instances = uleb(cursor);
        int direct = uleb(cursor);
        int virtual = uleb(cursor);
        require(statics <= tables.fields.size() - instances && direct <= tables.methods.size() - virtual);
        require(2L * (statics + instances) + 3L * (direct + virtual) <= cursor.remaining());
        boolean isInterface = (dex.getInt(classEntry + 4) & AccessFlags.ACC_INTERFACE) != 0;
        var declared = fields(classEntry).read(cursor, statics, instances, false, DexFieldSignature::parse).byId();

        // 两组方法各自从索引 0 开始累加差值, 不能沿用上一组的末尾索引.
        int index = 0;
        int selectedCode = 0;
        int selectedFlags = 0;
        int selectedId = -1;
        // 复用定位入口必经的 class_data 遍历, 只记录 16 位调用索引能引用的本类声明.
        var declarations = new HashMap<Integer, Integer>();
        for (int j = 0; j < direct + virtual; j++) {
            index = tables.methods.nextIndex(cursor, index, j == 0 || j == direct);
            int flags = uleb(cursor);
            int code = uleb(cursor);
            int method = tables.methods.at(index);
            require(dex.getChar(method) == ownerId && (code == 0) == ((flags & NO_CODE) != 0));
            require((j < direct) == ((flags & DIRECT_FLAGS) != 0));
            if (index <= 0xffff) {
                require(declarations.put(index, flags) == null);
            }
            if (code != 0) {
                tables.checkData(code, 16);
                require(code % 4 == 0);
            }
            if (tables.stringMatches(dex.getInt(method + 4), name)
                    && tables.protoMatches(dex.getChar(method + 2), proto)) {
                if (code == 0) {
                    progress.stage = DexDiagnostic.Reason.NO_CODE;
                    return Optional.empty();
                }
                require(selectedCode == 0);
                if (name.equals("<init>")) {
                    require(DexConstructorPairs.validFlags(flags) && proto.returnType().descriptorString().equals("V"));
                    require(!isInterface);
                } else if (name.equals("<clinit>")) {
                    require(flags == (ACC_CONSTRUCTOR | AccessFlags.ACC_STATIC));
                } else {
                    require(validMethodFlags(flags));
                }
                selectedId = index;
                selectedCode = code;
                selectedFlags = flags;
            }
        }
        // 被调方法可能排在入口之后, 必须等本类声明完整后再解析调用.
        if (selectedCode == 0) {
            return Optional.empty();
        }
        var result = readCode(selectedCode, selectedFlags, proto, declared, classEntry, declarations,
                annotationReader.methodAnnotations(dex.getInt(classEntry + 20), selectedId));
        if (name.equals("<init>") && !DexConstructorBridge.hasMarker(proto.descriptorString())) {
            // 合成委托的同类构造调用单独验证. 普通构造器不允许越过其他有副作用的指令搜索 super.
            progress.stage = DexDiagnostic.Reason.SUPER_CONSTRUCTOR;
            short[] words = result.units();
            String parent = tables.classOwner(dex.getInt(classEntry + 8));
            int pc = DexConstructorPairs.firstCall(words);
            if (pc >= 0) {
                var target = result.methods().get(Short.toUnsignedInt(words[pc + 1]));
                // 这里只约束首调用的所有者. 同类委托须在发射前进一步验证终点和字段初始化.
                require(target != null && target.name().equals("<init>")
                        && (target.owner().equals(parent) || target.owner().equals(tables.classOwner(ownerId))));
            } else {
                // 匿名回调允许先保存捕获变量, 由 DexCapturedAction 另行核准完整构造序列.
                require(parent.equals("java/lang/Object"));
            }
        }
        return Optional.of(result);
    }

    // 字段读取器仅绑定当前类的声明位置, 不在方法之间缓存可变状态.
    private DexFieldReader fields(int entry) {
        return new DexFieldReader(dex, tables, annotationReader, entry);
    }

    // 校验入参字数和代码范围, 保留每个代码单元的全部位.
    private DexCode readCode(int code, int flags, MethodTypeDesc proto, Map<Integer, DexCode.Field> declared,
                             int classEntry, Map<Integer, Integer> declarations, Annotations annotations) {
        int registers = dex.getChar(code);
        int inputs = dex.getChar(code + 2);
        int outputs = dex.getChar(code + 4);
        int tries = dex.getChar(code + 6);
        int debug = dex.getInt(code + 8);
        int count = dex.getInt(code + 12);
        require(inputs <= registers && count > 0 && count <= MAX_UNITS);
        tables.checkData(code + 16, 2 * count);
        int expected = (flags & AccessFlags.ACC_STATIC) == 0 ? 1 : 0;
        for (ClassDesc parameter : proto.parameterList()) {
            // 仅 long 和 double 本身占两个字, 数组始终是单字引用.
            expected += switch (parameter.descriptorString()) {
                case "J", "D" -> 2;
                default -> 1;
            };
        }
        require(inputs == expected);
        short[] units = new short[count];
        dex.position(code + 16).asShortBuffer().get(units);
        var refs = referenceReader.read(units, classEntry, declarations);
        var handlers = DexTryTable.read(dex, code + 16 + 2 * count, count, tries, tables::classOwner);
        return new DexCode(flags, registers, inputs, units, declared, refs.methods(), outputs, handlers, refs.types(),
                readParameterNames(debug, proto.parameterCount()), refs.strings(), refs.fields(),
                annotations.exceptions(), annotations.signature());
    }

    // 仅读取 debug_info_item 参数头, 不解释后续调试指令. 参数数不含接收者, 宽参数只计一次.
    private List<String> readParameterNames(int debug, int count) {
        if (debug == 0 || count == 0 || count > MAX_ARGUMENT_WORDS) {
            return List.of();
        }
        try {
            tables.checkData(debug, 2);
            ByteBuffer header = dex.duplicate().position(debug);
            uleb(header); // 跳过 line_start.
            if (uleb(header) != count || header.remaining() < count) {
                return List.of();
            }
            // 字符串查表使用独立游标, 不改变参数头或主缓冲区的位置.
            ByteBuffer text = dex.duplicate();
            var names = new LinkedHashSet<String>(count);
            for (int i = 0; i < count; i++) {
                int index = uleb(header) - 1; // uleb128p1 的零值表示缺名.
                if (index < 0 || index >= tables.strings.size()) {
                    return List.of();
                }
                String name = tables.memberText(text, index, MAX_MEMBER_NAME);
                if (!DexTypes.validName(name) || !names.add(name)) {
                    return List.of();
                }
            }
            return List.copyOf(names);
        } catch (IllegalArgumentException | IndexOutOfBoundsException | BufferUnderflowException invalid) {
            // 可选调试数据损坏不影响已验证的代码和成员表.
            return List.of();
        }
    }
}
