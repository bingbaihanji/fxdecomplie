package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_ABSTRACT;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_INTERFACE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PRIVATE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PROTECTED;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PUBLIC;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_STATIC;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_SYNTHETIC;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiPredicate;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/** 显式提供的 DEX 外部声明快照, 不加载类, 不持有归档或 ClassModel. */
public final class DexClassPath {
    // 只允许公开且非合成的成员类型参与源码名还原.
    private static final int ACCESS = ACC_PUBLIC | ACC_PRIVATE | ACC_PROTECTED | ACC_SYNTHETIC;
    // 损坏和重复的类仍占用名称, 不能回退到平台桩.
    private static final Declaration INVALID = new Declaration(null, Map.of(), Map.of(), Map.of(), "", false);
    // 无外部声明时共享实例, 供工作区按身份快速判断.
    private static final DexClassPath EMPTY = new DexClassPath(Map.of());
    // 只读声明索引.
    private final Map<String, Declaration> classes;

    /** 内外类各自记录的成员关系必须一致. */
    private record Inner(String outer, String name, int flags) {}

    /** 方法异常以名称和完整描述符为键, 不跨重载共享. */
    private record Declaration(DexHierarchy.Node node, Map<String, List<String>> exceptions,
                               Map<String, Inner> members, Map<String, String> genericMethods,
                               String signature, boolean plainType) {}

    // 构建结束后不再共享可变索引.
    private DexClassPath(Map<String, Declaration> classes) {
        this.classes = Map.copyOf(classes);
    }

    /** 只扫描指定的 JAR 和 AAR 根目录下的 classes.jar, 归档损坏或超出预算时拒绝整个请求. */
    public static DexClassPath of(List<Path> archives) throws IOException {
        var index = new Index();
        for (Path archive : Objects.requireNonNull(archives)) {
            index.scan(Objects.requireNonNull(archive));
        }
        return index.classes.isEmpty() ? EMPTY : new DexClassPath(index.classes);
    }

    /** 返回没有外部声明的类路径. */
    public static DexClassPath empty() {
        return EMPTY;
    }

    // 仅查索引, 不解析类, 无效声明也算存在.
    boolean contains(String owner) {
        return classes.containsKey(owner);
    }

    // 只有真正缺失的类才能回退到其他来源.
    private Declaration lookup(String owner) {
        var declaration = classes.get(owner);
        if (declaration == INVALID) {
            throw new IllegalArgumentException("损坏或重复的外部类: " + owner);
        }
        return declaration;
    }

    // 按内部名查询本地声明快照.
    Optional<DexHierarchy.Node> node(String owner) {
        return Optional.ofNullable(lookup(owner)).map(Declaration::node);
    }

    // 普通父边无法表达参数化继承和密封许可表, 不能只检查擦除后的父类名.
    boolean plainType(String owner) {
        var declaration = lookup(owner);
        return declaration != null && declaration.plainType;
    }

    // 在直接声明上查询, 不以擦除原型代替泛型推断.
    boolean genericMethod(String owner, String key) {
        var declaration = lookup(owner);
        return declaration != null && declaration.genericMethods.containsKey(key);
    }

    // 泛型接口投影需要真实的形参和返回值绑定, 不能只依赖擦除后的描述符.
    String classSignature(String owner) {
        var declaration = lookup(owner);
        return declaration == null ? "" : declaration.signature;
    }

    // 按完整原型取唯一的方法泛型签名.
    String methodSignature(String owner, String key) {
        var declaration = lookup(owner);
        return declaration == null ? "" : declaration.genericMethods.getOrDefault(key, "");
    }

    // 按声明顺序返回 Exceptions 属性中的内部名.
    List<String> exceptions(String owner, String key) {
        var declaration = lookup(owner);
        return declaration == null ? List.of() : declaration.exceptions.getOrDefault(key, List.of());
    }

    // 用于直接实现平台成员接口. 还需通过 sourceName 核对外围表中同一条声明.
    boolean publicMemberInterface(String owner) {
        var declaration = lookup(owner);
        var inner = declaration == null ? null : declaration.members.get(owner);
        return inner != null && inner.flags == (ACC_PUBLIC | ACC_STATIC | ACC_INTERFACE | ACC_ABSTRACT);
    }

    // 静态父类不允许隐含外围实例. 两端必须记录同一条公开静态成员声明.
    boolean publicStaticMemberClass(String owner) {
        var declaration = lookup(owner);
        var inner = declaration == null ? null : declaration.members.get(owner);
        return inner != null && inner.flags == (ACC_PUBLIC | ACC_STATIC) && sourceName(owner).isPresent();
    }

    // 沿公开成员链逐级核对 InnerClasses, 不对二进制名做全局替换.
    Optional<String> sourceName(String owner) {
        return sourceName(owner, (outer, name) -> true);
    }

    // 用作静态访问的表达式时, 每级成员名还必须排除外类同名字段的遮蔽.
    Optional<String> sourceName(String owner, BiPredicate<String, String> unshadowed) {
        var names = new ArrayDeque<String>();
        var current = lookup(owner);
        while (current != null && (current.node.flags() & ACCESS) == ACC_PUBLIC) {
            var inner = current.members.get(owner);
            if (inner == null) {
                if (names.isEmpty() || owner.contains("$")) {
                    return Optional.empty();
                }
                return Optional.of(owner.replace('/', '.') + "." + String.join(".", names));
            }
            current = lookup(inner.outer);
            if (current == null || !inner.equals(current.members.get(owner))
                    || !unshadowed.test(inner.outer, inner.name)) {
                return Optional.empty();
            }
            names.addFirst(inner.name);
            owner = inner.outer;
        }
        return Optional.empty();
    }

    /** 一次构建共用预算, 防止多个归档或压缩条目绕过限制. */
    private static final class Index {
        // 限制外层文件, 嵌套 JAR 和单个 class 的大小.
        private static final int MAX_ARCHIVE = 256 << 20;
        private static final int MAX_JAR = 64 << 20;
        private static final int MAX_CLASS = 4 << 20;
        // 分别限制条目数, 累计解压量和声明快照的规模.
        private int entries = 100_000;
        private long remaining = 256L << 20;
        private long metadata = 64L << 20;
        // 扫描期间独占的声明索引.
        private final Map<String, Declaration> classes = new HashMap<>();

        // 通过中央目录定位外层条目, 不解压无关资源.
        private void scan(Path path) throws IOException {
            boolean aar = path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".aar");
            if (Files.size(path) > MAX_ARCHIVE) {
                throw new IOException("归档过大: " + path);
            }
            try (var zip = new ZipFile(path.toFile())) {
                boolean found = false;
                for (var files = zip.entries(); files.hasMoreElements();) {
                    var entry = files.nextElement();
                    String name = entry.getName();
                    checkEntry(name);
                    if (aar ? !name.equals("classes.jar") : !isClass(name)) {
                        continue;
                    }
                    try (var input = zip.getInputStream(entry)) {
                        if (aar) {
                            if (found) {
                                throw new IOException("重复的 classes.jar: " + path);
                            }
                            found = true;
                            nested(read(input, entry, MAX_JAR));
                        } else {
                            add(name, read(input, entry, MAX_CLASS));
                        }
                    }
                }
            }
        }

        // 流式读取内层条目, 即使跳过资源也计入解压预算. ZipInputStream 自身不检查尾目录.
        private void nested(byte[] bytes) throws IOException {
            int count = 0;
            try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
                for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                    count++;
                    String name = entry.getName();
                    checkEntry(name);
                    if (isClass(name)) {
                        add(name, read(zip, entry, MAX_CLASS));
                    } else if ((remaining -= zip.skip(remaining + 1)) < 0) {
                        throw new IOException("嵌套资源过大");
                    }
                }
            }
            // 校验普通 ZIP 的目录尾记录及条目数, 不接受截断的 classes.jar.
            var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            int end = bytes.length - ZipFile.ENDHDR;
            for (int i = end; i >= Math.max(0, end - 0xffff); i--) {
                if (buffer.getInt(i) == ZipFile.ENDSIG && buffer.getChar(i + ZipFile.ENDCOM) == end - i
                        && buffer.getChar(i + ZipFile.ENDTOT) == count
                        && buffer.getInt(i + ZipFile.ENDOFF) + (long) buffer.getInt(i + ZipFile.ENDSIZ) == i) {
                    return;
                }
            }
            throw new IOException("损坏的 classes.jar");
        }

        // 不按运行中的 JDK 版本选择多版本 JAR 的覆盖层.
        private static boolean isClass(String name) {
            return name.endsWith(".class") && !name.startsWith("META-INF/") && !name.equals("module-info.class");
        }

        // 限制索引键和条目数量.
        private void checkEntry(String name) throws IOException {
            if (--entries < 0 || name.length() > 4096 || Thread.currentThread().isInterrupted()) {
                throw new IOException("类路径扫描中止: 条目超限或线程中断");
            }
        }

        // 不信任声明长度, 对实际解压量和 CRC 同时校验.
        private byte[] read(InputStream input, ZipEntry entry, int limit) throws IOException {
            byte[] bytes = input.readNBytes(limit + 1);
            var crc = new CRC32();
            crc.update(bytes);
            if (bytes.length > limit || (remaining -= bytes.length) < 0 || bytes.length != entry.getSize()
                    || crc.getValue() != entry.getCrc()) {
                throw new IOException("归档条目损坏或超限: " + entry.getName());
            }
            return bytes;
        }

        // 先占用内部名, 即使首份损坏也不允许后来的声明胜出.
        private void add(String name, byte[] bytes) throws IOException {
            String owner = name.substring(0, name.length() - ".class".length());
            charge(owner.length());
            if (classes.containsKey(owner)) {
                classes.put(owner, INVALID);
                return;
            }
            try {
                var model = ClassFile.of().parse(bytes);
                classes.put(owner, owner.equals(model.thisClass().asInternalName()) && DexTypes.validOwner(owner)
                        ? declaration(owner, model) : INVALID);
            } catch (IllegalArgumentException | IndexOutOfBoundsException invalid) {
                classes.put(owner, INVALID);
            }
        }

        // 按展开后的名称和描述符计费, 防止重复引用同一常量池项放大内存占用.
        private void charge(int length) throws IOException {
            if ((metadata -= 48L + length) < 0) {
                throw new IOException("类路径声明过多");
            }
        }

        // 只复制声明, 不访问方法体, 不解析或加载依赖类.
        private Declaration declaration(String owner, ClassModel model) throws IOException {
            var fields = new ArrayList<DexHierarchy.Member>();
            var methods = new ArrayList<DexCode.Method>();
            var exceptions = new HashMap<String, List<String>>();
            boolean initialized = model.methods().stream().anyMatch(method -> method.methodName().equalsString("<clinit>")
                    && method.methodType().equalsString("()V") && (method.flags().flagsMask() & ACC_STATIC) != 0);
            for (var field : model.fields()) {
                String name = field.fieldName().stringValue();
                String descriptor = field.fieldType().stringValue();
                charge(name.length() + descriptor.length());
                field.fieldTypeSymbol();
                // 旧版 class 可用独立属性标记合成字段. 保留声明参与隐藏检查, 但不允许源码引用.
                int flags = field.flags().flagsMask();
                if (field.findAttribute(Attributes.synthetic()).isPresent()) {
                    flags |= ACC_SYNTHETIC;
                }
                fields.add(new DexHierarchy.Member(owner, name, descriptor, flags,
                        initialized && field.findAttribute(Attributes.constantValue()).isEmpty()));
            }
            var genericMethods = new HashMap<String, String>();
            for (var method : model.methods()) {
                String name = method.methodName().stringValue();
                String descriptor = method.methodType().stringValue();
                charge(name.length() + descriptor.length());
                method.methodTypeSymbol();
                int flags = method.flags().flagsMask();
                if (name.equals("<init>") || name.equals("<clinit>")) {
                    flags |= DexMemberFlags.ACC_CONSTRUCTOR;
                }
                methods.add(new DexCode.Method(owner, name, descriptor, flags));
                for (var signature : method.findAttributes(Attributes.signature())) {
                    String text = signature.signature().stringValue();
                    charge(name.length() + descriptor.length() + text.length());
                    if (text.isEmpty() || genericMethods.put(name + descriptor, text) != null) {
                        return INVALID;
                    }
                }
                for (var attribute : method.findAttributes(Attributes.exceptions())) {
                    var types = new ArrayList<String>();
                    for (var type : attribute.exceptions()) {
                        String exception = type.asInternalName();
                        charge(exception.length());
                        if (!DexTypes.validOwner(exception)) {
                            return INVALID;
                        }
                        types.add(exception);
                    }
                    if (exceptions.put(name + descriptor, List.copyOf(types)) != null) {
                        return INVALID;
                    }
                }
            }
            int flags = model.flags().flagsMask();
            if (model.findAttribute(Attributes.synthetic()).isPresent()) {
                flags |= ACC_SYNTHETIC;
            }
            String parent = model.superclass().map(ClassEntry::asInternalName).orElse(null);
            if (owner.equals("java/lang/Object") != (parent == null) || owner.equals(parent)
                    || (flags & ACC_INTERFACE) != 0 && !"java/lang/Object".equals(parent)) {
                return INVALID;
            }
            var interfaces = model.interfaces().stream().map(ClassEntry::asInternalName).toList();
            charge(interfaces.size() * 8);
            var node = new DexHierarchy.Node(flags, parent, interfaces, methods, fields);
            var signatures = model.findAttributes(Attributes.signature());
            String signature = signatures.isEmpty() ? "" : signatures.getFirst().signature().stringValue();
            charge(signature.length());
            if (signatures.size() > 1 || !signatures.isEmpty() && signature.isEmpty()) {
                return INVALID;
            }
            boolean plain = signature.isEmpty() && model.findAttribute(Attributes.permittedSubclasses()).isEmpty();
            return new Declaration(node, Map.copyOf(exceptions), members(owner, model),
                    Map.copyOf(genericMethods), signature, plain);
        }

        // 仅认可本类作为内类或直接外类的记录, 忽略引用其他类时附带的条目.
        private Map<String, Inner> members(String owner, ClassModel model) throws IOException {
            var attributes = model.findAttributes(Attributes.innerClasses());
            if (attributes.size() != 1 || model.findAttribute(Attributes.enclosingMethod()).isPresent()) {
                return Map.of();
            }
            var members = new HashMap<String, Inner>();
            for (var info : attributes.getFirst().classes()) {
                String inner = info.innerClass().asInternalName();
                String outer = info.outerClass().map(ClassEntry::asInternalName).orElse("");
                if (!owner.equals(inner) && !owner.equals(outer)) {
                    continue;
                }
                String name = info.innerName().map(n -> n.stringValue()).orElse("");
                charge(inner.length() + outer.length() + name.length());
                if ((info.flagsMask() & ACCESS) == ACC_PUBLIC && DexTypes.validName(name) && DexTypes.validOwner(name)
                        && inner.equals(outer + "$" + name)
                        && members.put(inner, new Inner(outer, name, info.flagsMask())) != null) {
                    return Map.of();
                }
            }
            return Map.copyOf(members);
        }
    }
}
