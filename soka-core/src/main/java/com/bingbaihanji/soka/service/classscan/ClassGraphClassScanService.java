package com.bingbaihanji.soka.service.classscan;

import com.bingbaihanji.soka.model.workspace.ClassIndexEntry;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.service.task.BackgroundTasks;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * ClassGraph 实现的扫描服务 — 将 ClassGraph 内部 API 适配为 ClassScanService.
 *
 * <p>这是 classgraph 包的唯一切入点,所有业务代码通过此实现访问扫描能力.</p>
 *
 * @author bingbaihanji
 */
public class ClassGraphClassScanService implements ClassScanService {

    private static final Logger log = LoggerFactory.getLogger(ClassGraphClassScanService.class);

    private static byte[] readBytes(ClassIndexEntry entry) {
        try {
            // 扫描只读取当前类字节做 ASM 解析,不写入 FileTreeNode 的字节缓存,
            // 避免全量扫描时把大量 class 字节保留在内存中
            return entry.readBytes();
        } catch (Exception e) {
            log.warn("Failed to read class bytes: {}", entry.fullPath(), e);
            return null;
        }
    }

    private static RawClassMetadata parseClassBytes(byte[] bytes, String fullPath,
                                                    ClassScanOptions options) {
        try {
            ClassReader reader = new ClassReader(bytes);
            RawVisitor visitor = new RawVisitor(options.enableFieldInfo(),
                    options.enableMethodInfo(), options.enableAnnotationInfo());
            reader.accept(visitor,
                    ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return new RawClassMetadata(
                    visitor.name, visitor.access, visitor.superName,
                    List.copyOf(visitor.interfaces),
                    visitor.fieldMetas == null ? List.of() : List.copyOf(visitor.fieldMetas),
                    visitor.methodMetas == null ? List.of() : List.copyOf(visitor.methodMetas),
                    visitor.annotations == null ? List.of() : List.copyOf(visitor.annotations),
                    visitor.sourceFile, fullPath
            );
        } catch (Exception e) {
            log.warn("ASM parse failed for: {}", fullPath, e);
            return null;
        }
    }

    private static ClassMetadata convertToMetadata(RawClassMetadata raw,
                                                   ClassScanOptions options) {
        List<FieldMetadata> fields = List.of();
        List<MethodMetadata> methods = List.of();
        List<AnnotationMetadata> annotations = List.of();

        if (options.enableFieldInfo() && raw.fields != null) {
            List<FieldMetadata> converted = new ArrayList<>(raw.fields.size());
            for (RawFieldData fd : raw.fields) {
                converted.add(new FieldMetadata(
                        fd.name, fd.descriptor, fd.signature,
                        fd.access, fd.constantValue, List.of()
                ));
            }
            fields = List.copyOf(converted);
        }

        if (options.enableMethodInfo() && raw.methods != null) {
            List<MethodMetadata> converted = new ArrayList<>(raw.methods.size());
            for (RawMethodData md : raw.methods) {
                converted.add(new MethodMetadata(
                        md.name, md.descriptor, md.signature,
                        md.access,
                        parseParameterTypes(md.descriptor),
                        parseReturnType(md.descriptor),
                        List.of()
                ));
            }
            methods = List.copyOf(converted);
        }

        if (options.enableAnnotationInfo() && raw.annotations != null) {
            List<AnnotationMetadata> converted = new ArrayList<>(raw.annotations.size());
            for (String annName : raw.annotations) {
                converted.add(new AnnotationMetadata(annName, Map.of()));
            }
            annotations = List.copyOf(converted);
        }

        List<String> interfaceNames = raw.interfaces != null ? raw.interfaces : List.of();
        return new ClassMetadata(
                raw.name, raw.access,
                raw.superName,
                interfaceNames, fields, methods, annotations,
                raw.fullPath, false
        );
    }

    private static ClassMetadata externalMetadata(String name, int modifiers) {
        // 外部类只有基本信息,没有字段/方法/注解/关系细节
        return new ClassMetadata(
                name, modifiers,
                null,
                List.of(), List.of(), List.of(), List.of(),
                null, true
        );
    }

    /**
     * 从方法描述符中解析参数类型列表.
     * 例如 "(ILjava/lang/String;)V" → ["I", "java/lang/String"]
     */
    private static List<String> parseParameterTypes(String descriptor) {
        if (descriptor == null || descriptor.isBlank()) {
            return List.of();
        }
        org.objectweb.asm.Type methodType = org.objectweb.asm.Type.getMethodType(descriptor);
        org.objectweb.asm.Type[] argTypes = methodType.getArgumentTypes();
        if (argTypes.length == 0) {
            return List.of();
        }
        List<String> result = new ArrayList<>(argTypes.length);
        for (org.objectweb.asm.Type t : argTypes) {
            result.add(t.getInternalName());
        }
        return List.copyOf(result);
    }

    /**
     * 从方法描述符中解析返回类型.
     * 例如 "(ILjava/lang/String;)V" → "V"
     */
    private static String parseReturnType(String descriptor) {
        if (descriptor == null || descriptor.isBlank()) {
            return "V";
        }
        org.objectweb.asm.Type methodType = org.objectweb.asm.Type.getMethodType(descriptor);
        return methodType.getReturnType().getInternalName();
    }

    @Override
    public ClassScanResult scan(ClassScanRequest request) {
        if (request == null || request.workspace() == null) {
            return new ClassScanResult(Map.of());
        }

        Workspace workspace = request.workspace();
        Predicate<String> classFilter = request.classFilter();
        ClassScanOptions options = request.options();

        WorkspaceIndex index = workspace.getIndex();
        if (index == null || index == WorkspaceIndex.EMPTY) {
            return new ClassScanResult(Map.of(), new ScanStatistics(0, 0, 0, 0, 0));
        }

        long start = System.currentTimeMillis();
        int skippedFileCount = 0;
        int scannedCount = 0;
        Map<String, ClassMetadata> result = new LinkedHashMap<>();

        // 单遍解析并直接转换为项目 DTO,避免 RawClassMetadata / ClassInfo / ClassMetadata
        // 三套中间结构同时驻留内存;外部类按首次引用先登记占位,若后续扫描到同名类则覆盖.
        for (ClassIndexEntry entry : index.classes()) {
            if (Thread.currentThread().isInterrupted()) {
                throw new CancellationException("Class scan interrupted");
            }
            String internalName = entry.internalName();
            if (classFilter != null && !classFilter.test(internalName)) {
                continue;
            }
            byte[] bytes = readBytes(entry);
            if (bytes == null) {
                skippedFileCount++;
                continue;
            }
            RawClassMetadata raw = parseClassBytes(bytes, entry.fullPath(), options);
            if (raw == null) {
                skippedFileCount++;
                continue;
            }
            scannedCount++;
            result.put(raw.name, convertToMetadata(raw, options));

            for (String itfName : raw.interfaces) {
                result.putIfAbsent(itfName, externalMetadata(itfName, Opcodes.ACC_INTERFACE));
            }
            if (raw.superName != null && !"java/lang/Object".equals(raw.superName)) {
                result.putIfAbsent(raw.superName, externalMetadata(raw.superName, 0));
            }
        }

        long elapsed = System.currentTimeMillis() - start;
        int totalCount = result.size();
        int externalCount = totalCount - scannedCount;

        ScanStatistics stats = new ScanStatistics(
                totalCount, scannedCount, externalCount, skippedFileCount, elapsed
        );

        return new ClassScanResult(result, stats);
    }

    @Override
    public CompletableFuture<ClassScanResult> scanAsync(ClassScanRequest request) {
        CompletableFuture<ClassScanResult> future = new CompletableFuture<>();
        BackgroundTasks.run(BackgroundTasks.PoolType.IO,
                "ClassScan-" + request.workspace().getName(), () -> {
                    try {
                        ClassScanResult result = scan(request);
                        future.complete(result);
                    } catch (Exception e) {
                        future.completeExceptionally(e);
                    }
                });
        return future;
    }

    @Override
    public void cancel(ClassScanRequest request) {
        // 当前实现不支持取消单个请求
        // 保留此方法供将来实现(Phase 4 Pipeline 拆分后可支持)
    }

    // ─── 内部类型 ───

    private record RawClassMetadata(String name, int access, String superName,
                                    List<String> interfaces,
                                    List<RawFieldData> fields,
                                    List<RawMethodData> methods,
                                    List<String> annotations,
                                    String sourceFile, String fullPath) {}

    private record RawFieldData(String name, String descriptor, String signature,
                                int access, Object constantValue) {}

    private record RawMethodData(String name, String descriptor, String signature,
                                 int access) {}

    private static final class RawVisitor extends ClassVisitor {

        final List<String> interfaces = new ArrayList<>();

        final List<String> annotations;

        final List<RawFieldData> fieldMetas;

        final List<RawMethodData> methodMetas;

        final boolean collectFields;

        final boolean collectMethods;

        String name;

        int access;

        String superName;

        String sourceFile;

        RawVisitor(boolean collectFields, boolean collectMethods, boolean collectAnnotations) {
            super(Opcodes.ASM9);
            this.collectFields = collectFields;
            this.collectMethods = collectMethods;
            this.annotations = collectAnnotations ? new ArrayList<>() : null;
            this.fieldMetas = collectFields ? new ArrayList<>() : null;
            this.methodMetas = collectMethods ? new ArrayList<>() : null;
        }

        @Override
        public void visit(int version, int access, String name, String sig,
                          String superName, String[] interfaces) {
            this.name = name;
            this.access = access;
            this.superName = superName;
            if (interfaces != null) {
                this.interfaces.addAll(List.of(interfaces));
            }
        }

        @Override
        public void visitSource(String source, String debug) {
            this.sourceFile = source;
        }

        @Override
        public org.objectweb.asm.AnnotationVisitor visitAnnotation(String desc, boolean visible) {
            if (annotations == null) {
                return null;
            }
            org.objectweb.asm.Type t = org.objectweb.asm.Type.getType(desc);
            String n = t.getInternalName();
            if (n != null && !n.isBlank()) {
                annotations.add(n);
            }
            return null;
        }

        @Override
        public org.objectweb.asm.FieldVisitor visitField(int access, String name,
                                                         String desc, String sig,
                                                         Object value) {
            if (fieldMetas != null) {
                fieldMetas.add(new RawFieldData(name, desc, sig, access, value));
            }
            return null;
        }

        @Override
        public org.objectweb.asm.MethodVisitor visitMethod(int access, String name,
                                                           String desc, String sig,
                                                           String[] exceptions) {
            if (methodMetas != null) {
                methodMetas.add(new RawMethodData(name, desc, sig, access));
            }
            return null;
        }
    }
}
