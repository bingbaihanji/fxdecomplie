package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.soka.bytecode.ClassFileMetadata.MemberInfo;
import com.bingbaihanji.soka.bytecode.ClassFileParser;
import com.bingbaihanji.soka.bytecode.DexDeclaration;
import com.bingbaihanji.soka.model.android.DexClassInfo;
import org.objectweb.asm.Opcodes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;
import javax.tools.DiagnosticCollector;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/** 隔离复编 DEX 候选. 不加载应用类, 不执行注解处理器, 不写入文件系统. */
final class DexCandidateCompiler extends ForwardingJavaFileManager<StandardJavaFileManager> {
    private static final Logger log = LoggerFactory.getLogger(DexCandidateCompiler.class);
    // 批量导出时限制 javac 的并行内存开销.
    private static final Semaphore COMPILERS = new Semaphore(2, true);
    // 同一标志位在类, 方法和字段上可能有不同含义, 按声明类型分别检查.
    private static final int ACCESS = Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE
            | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL;
    private static final int TYPE = ACCESS | Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE
            | Opcodes.ACC_ANNOTATION | Opcodes.ACC_ENUM;
    private static final int FIELD = ACCESS | Opcodes.ACC_VOLATILE | Opcodes.ACC_TRANSIENT | Opcodes.ACC_ENUM;
    private static final int METHOD = ACCESS | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE
            | Opcodes.ACC_SYNCHRONIZED | Opcodes.ACC_VARARGS;
    private static final int DEX_DECLARED_SYNCHRONIZED = 0x20000;
    // 每个编译任务使用独立文件管理器, 不复用其他类的输出或 URI.
    private int nextHeader;
    private final String owner;
    private final Map<String, List<DexClassInfo>> packages;
    private final Map<String, byte[]> dexFiles;
    private final Map<String, ByteArrayOutputStream> outputs = new HashMap<>();

    // 每次验证使用独立的输出空间.
    private DexCandidateCompiler(StandardJavaFileManager manager, String owner,
                                 Map<String, List<DexClassInfo>> packages, Map<String, byte[]> dexFiles) {
        super(manager);
        this.owner = owner;
        this.packages = packages;
        this.dexFiles = dexFiles;
    }

    // 不把宿主, 插件或原始目标类放入 classpath. 缺失依赖不降级为仅检查语法.
    static boolean verify(DexClassInfo target, String source, Map<String, List<DexClassInfo>> packages,
                          List<Path> libraries, Map<String, byte[]> dexFiles) throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return false;
        }
        try {
            COMPILERS.acquire();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        }
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null)) {
            manager.setLocationFromPaths(StandardLocation.CLASS_PATH, libraries.stream()
                    .filter(path -> path.toString().endsWith(".jar")).toList());
            manager.setLocation(StandardLocation.SOURCE_PATH, List.of());
            String owner = target.internalName();
            var files = new DexCandidateCompiler(manager, owner, packages, dexFiles);
            var uri = URI.create("mem:///" + owner + ".java");
            var input = new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
                /** 只提供候选源码, 不允许 javac 发现其他源文件. */
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return source;
                }
            };
            var options = List.of("--release", "17", "-proc:none", "-implicit:none", "-g:none", "-Xmaxerrs", "1");
            if (!compiler.getTask(null, files, diagnostics, options, null, List.of(input)).call()) {
                diagnostics.getDiagnostics().stream().findFirst().ifPresent(error ->
                        log.debug("候选复编失败: {}:{} {}", owner, error.getLineNumber(), error.getCode()));
                return false;
            }
            return files.matches(target);
        } finally {
            COMPILERS.release();
        }
    }

    /** 优先提供工作区同包声明, 排除当前编译单元及其内部类. */
    @Override
    public Iterable<JavaFileObject> list(Location location, String pkg, Set<JavaFileObject.Kind> kinds,
                                         boolean recurse) throws IOException {
        var external = super.list(location, pkg, kinds, recurse);
        if (location != StandardLocation.CLASS_PATH || !kinds.contains(JavaFileObject.Kind.CLASS)) {
            return external;
        }
        var result = new ArrayList<JavaFileObject>();
        var local = packages.getOrDefault(pkg, List.of());
        for (var info : local) {
            if (!belongsToTarget(info.internalName())) {
                result.add(new Header(info, nextHeader++));
            }
        }
        for (var file : external) {
            String name = super.inferBinaryName(location, file).replace('.', '/');
            if (!belongsToTarget(name)) {
                result.add(file);
            }
        }
        return result;
    }

    // 不允许外部库中的目标副本补全缺失成员.
    private boolean belongsToTarget(String name) {
        return name.equals(owner) || name.startsWith(owner + "$");
    }

    /** 按名称查找也不能绕过包枚举中的目标排除规则. */
    @Override
    public JavaFileObject getJavaFileForInput(Location location, String name, JavaFileObject.Kind kind)
            throws IOException {
        if (location == StandardLocation.CLASS_PATH && belongsToTarget(name.replace('.', '/'))) {
            return null;
        }
        return super.getJavaFileForInput(location, name, kind);
    }

    /** DEX 声明使用原始二进制名称. */
    @Override
    public String inferBinaryName(Location location, JavaFileObject file) {
        return file instanceof Header header ? header.info.internalName().replace('/', '.')
                : super.inferBinaryName(location, file);
    }

    /** 编译器只能生成目标类及其内部类, 字节保留在本次验证的内存中. */
    @Override
    public JavaFileObject getJavaFileForOutput(Location location, String name, JavaFileObject.Kind kind,
                                               javax.tools.FileObject sibling) throws IOException {
        String internal = name.replace('.', '/');
        if (kind != JavaFileObject.Kind.CLASS || !belongsToTarget(internal) || outputs.containsKey(internal)) {
            throw new IOException("候选编译产生非预期的类: " + name);
        }
        var bytes = new ByteArrayOutputStream();
        outputs.put(internal, bytes);
        return new SimpleJavaFileObject(URI.create("mem:///out/" + internal + ".class"), kind) {
            /** 不允许回退为磁盘输出. */
            @Override
            public OutputStream openOutputStream() {
                return bytes;
            }
        };
    }

    // 编译成功不代表签名正确, 还需对照原始声明和擦除后的描述符.
    private boolean matches(DexClassInfo target) throws IOException {
        if (!outputs.containsKey(owner)) {
            return false;
        }
        try {
            var actual = ClassFileParser.parse(outputs.get(owner).toByteArray());
            return owner.equals(actual.internalName()) && target.superName().equals(actual.superName())
                    && target.interfaces().equals(actual.interfaces())
                    && (target.accessFlags() & TYPE) == (actual.accessFlags() & TYPE)
                    && signatures(target.fieldSignatures(), FIELD).equals(signatures(actual.fields(), FIELD))
                    && signatures(target.methodSignatures(), METHOD).equals(signatures(actual.methods(), METHOD));
        } catch (ClassFileParser.ClassFormatException invalid) {
            throw new IOException("无法读取候选编译产物", invalid);
        }
    }

    // javac 和 D8 的合成桥和访问器可以不同, 不忽略普通构造器或静态初始化器.
    private static Set<MemberInfo> signatures(List<MemberInfo> members, int mask) {
        return members.stream().filter(member -> (member.accessFlags() & Opcodes.ACC_SYNTHETIC) == 0)
                .map(member -> {
                    int flags = member.accessFlags();
                    if (mask == METHOD && (flags & DEX_DECLARED_SYNCHRONIZED) != 0) {
                        flags |= Opcodes.ACC_SYNCHRONIZED;
                    }
                    return new MemberInfo(flags & mask, member.name(), member.descriptor());
                })
                .collect(Collectors.toSet());
    }

    /** 仅在 javac 真正引用时编码头部, 避免为整个 APK 生成 class. */
    private final class Header extends SimpleJavaFileObject {
        private final DexClassInfo info;

        // 混淆后的名字不作为文件路径.
        private Header(DexClassInfo info, int id) {
            super(URI.create("mem:///headers/" + id + ".class"), Kind.CLASS);
            this.info = info;
        }

        /** 按需读取无方法体声明. */
        @Override
        public InputStream openInputStream() throws IOException {
            var bytes = DexDeclaration.forCompilation(info, dexFiles.get(info.dexEntryName()));
            return new ByteArrayInputStream(bytes);
        }
    }
}
