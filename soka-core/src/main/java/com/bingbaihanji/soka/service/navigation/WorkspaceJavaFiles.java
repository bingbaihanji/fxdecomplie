package com.bingbaihanji.soka.service.navigation;

import com.bingbaihanji.soka.bytecode.DexDeclaration;
import com.bingbaihanji.soka.model.workspace.ClassIndexEntry;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;

import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 只向 javac 暴露 JDK 与工作区类文件. 不加载用户类, 不查询宿主或插件类路径. */
final class WorkspaceJavaFiles extends ForwardingJavaFileManager<StandardJavaFileManager> {
    private final Map<String, List<ClassIndexEntry>> packages;
    private final NavigationNames names;
    // 同一个索引条目重复枚举时使用同一 URI, 不依赖可能冲突的标识哈希.
    private final Map<ClassIndexEntry, Integer> fileIds = new IdentityHashMap<>();

    /** 仅按包组织索引引用, class 字节在 javac 实际读取时获取. */
    WorkspaceJavaFiles(StandardJavaFileManager manager, WorkspaceIndex index, NavigationNames names)
            throws IOException {
        super(manager);
        manager.setLocation(StandardLocation.CLASS_PATH, List.of());
        manager.setLocation(StandardLocation.SOURCE_PATH, List.of());
        packages = index.classesByPackage();
        this.names = names;
    }

    @Override
    public Iterable<JavaFileObject> list(Location location, String pkg, Set<JavaFileObject.Kind> kinds,
                                         boolean recurse) throws IOException {
        if (location != StandardLocation.CLASS_PATH) {
            return super.list(location, pkg, kinds, recurse);
        }
        if (!kinds.contains(JavaFileObject.Kind.CLASS)) {
            return List.of();
        }
        if (!recurse) {
            return packages.getOrDefault(pkg, List.of()).stream().<JavaFileObject>map(ClassFile::new).toList();
        }
        return packages.entrySet().stream()
                .filter(e -> pkg.isEmpty() || e.getKey().equals(pkg) || e.getKey().startsWith(pkg + "."))
                .flatMap(e -> e.getValue().stream()).<JavaFileObject>map(ClassFile::new).toList();
    }

    @Override
    public String inferBinaryName(Location location, JavaFileObject file) {
        return file instanceof ClassFile binary ? names.map(binary.entry.internalName()).replace('/', '.')
                : super.inferBinaryName(location, file);
    }

    /** 使用独立的逻辑 URI, 不将混淆类名作为文件路径. */
    private final class ClassFile extends SimpleJavaFileObject {
        private final ClassIndexEntry entry;

        ClassFile(ClassIndexEntry entry) {
            super(URI.create("mem:///classes/" + fileIds.computeIfAbsent(entry, key -> fileIds.size()) + ".class"),
                    Kind.CLASS);
            this.entry = entry;
        }

        @Override
        public InputStream openInputStream() throws IOException {
            byte[] bytes = entry.dexInfo() == null ? entry.readBytes() : DexDeclaration.encode(entry.dexInfo());
            if (bytes == null) {
                throw new IOException("Class unavailable: " + entry.internalName());
            }
            return new ByteArrayInputStream(names.headers(bytes));
        }
    }
}
