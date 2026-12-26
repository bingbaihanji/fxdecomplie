package com.bingbaihanji.soka.plugins.jadx;

import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import jadx.api.ICodeInfo;
import jadx.api.JadxArgs;
import jadx.api.JavaClass;
import jadx.core.dex.attributes.AType;
import jadx.core.dex.nodes.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.List;
import java.util.function.Consumer;

/**
 * Soka 到jadx 内核的稳定边界 
 */
public final class JadxDecompilerFacade {

    private static final Logger log = LoggerFactory.getLogger(JadxDecompilerFacade.class);

    private static final JadxDecompilerFacade INSTANCE = new JadxDecompilerFacade();

    private final JadxInputBuilder inputBuilder = new JadxInputBuilder();

    private JadxDecompilerFacade() {
    }

    public static JadxDecompilerFacade getInstance() {
        return INSTANCE;
    }

    private static String sanitize(String message) {
        return (message == null || message.isBlank() ? "unknown error" : message)
                .replace("*/", "* /")
                .replace("\r", " ")
                .replace("\n", " ");
    }

    /** 判断异常是否由线程中断/取消引起 */
    private static boolean isInterruptRelated(Throwable ex) {
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof InterruptedException
                    || cause instanceof java.util.concurrent.CancellationException
                    || "Thread interrupted".equalsIgnoreCase(cause.getMessage())) {
                return true;
            }
            cause = cause.getCause();
        }
        return Thread.currentThread().isInterrupted();
    }

    public String decompile(JadxDecompilerRequest request) {
        return decompile(request, null);
    }

    // 两种输入统一结果与诊断协议.
    String decompile(JadxDecompilerRequest request, DexDecompiler.Input dex) {
        JadxDecompilerResult result = decompileResult(request, dex);
        if (result.isSuccess()) {
            return result.source();
        }
        if (result.status() == JadxResultStatus.PARTIAL) {
            return "// JADX partial: errors in target class\n" + result.source();
        }
        JadxDiagnostic diag = result.diagnostic();
        return "// jadx decompile failed: " + sanitize(diag != null ? diag.message() : "unknown error")
                + "\n// Class: " + (diag != null && diag.className() != null
                ? diag.className() : "(unknown)");
    }

    /**
     * 结构化反编译,返回包含状态和诊断信息的结果对象
     */
    public JadxDecompilerResult decompileResult(JadxDecompilerRequest request) {
        return decompileResult(request, null);
    }

    // 原生输入只解析包含目标类的 DEX, 不读转换后的 class.
    private JadxDecompilerResult decompileResult(JadxDecompilerRequest request, DexDecompiler.Input dex) {
        return decompileResult(request, dex, null);
    }

    // 可选的元数据读取在关闭 JADX 前完成. 只读定位请求不得回写项目重命名.
    JadxDecompilerResult decompileResult(JadxDecompilerRequest request, DexDecompiler.Input dex,
                                         Consumer<ICodeInfo> positions) {
        long start = System.currentTimeMillis();
        String typeName = request == null ? "" : request.typeName();
        try {
            JadxInputPlan inputPlan = dex == null ? inputBuilder.build(request) : inputBuilder.buildDex(request, dex);
            JadxArgs args = JadxArgsFactory.create(request.options());
            try (jadx.api.JadxDecompiler jadx =
                         new jadx.api.JadxDecompiler(args)
            ) {
                jadx.addCustomCodeLoader(inputPlan.codeLoader());
                jadx.load();

                List<JavaClass> classes = jadx.getClassesWithInners();
                if (classes.isEmpty()) {
                    long elapsed = System.currentTimeMillis() - start;
                    log.warn("jadx decompile: no classes loaded for {}", inputPlan.targetType());
                    return new JadxDecompilerResult(null, JadxResultStatus.NO_CLASSES_LOADED,
                            new JadxDiagnostic(JadxResultStatus.NO_CLASSES_LOADED,
                                    "no classes loaded", inputPlan.targetType(), elapsed));
                }

                JavaClass targetClass = JadxOutputSelector.select(classes, inputPlan.targetType());
                if (targetClass == null) {
                    return new JadxDecompilerResult(null, JadxResultStatus.TARGET_NOT_FOUND,
                            new JadxDiagnostic(JadxResultStatus.TARGET_NOT_FOUND, "target class not found",
                                    inputPlan.targetType(), System.currentTimeMillis() - start));
                }

                String source = targetClass.getCode();
                long elapsed = System.currentTimeMillis() - start;
                if (source == null || source.isBlank()) {
                    log.warn("jadx decompile returned empty: {} ({}ms, deps={})",
                            inputPlan.targetType(), elapsed, inputPlan.dependencyClasses());
                    return new JadxDecompilerResult(null, JadxResultStatus.EMPTY_OUTPUT,
                            new JadxDiagnostic(JadxResultStatus.EMPTY_OUTPUT,
                                    "empty output", inputPlan.targetType(), elapsed));
                }

                if (hasErrors(targetClass)) {
                    return new JadxDecompilerResult(source, JadxResultStatus.PARTIAL,
                            new JadxDiagnostic(JadxResultStatus.PARTIAL, "errors in target class",
                                    inputPlan.targetType(), elapsed));
                }
                if (positions != null) {
                    positions.accept(targetClass.getCodeInfo());
                } else if (args.isDeobfuscationOn()) {
                    JadxProjectRenameSynchronizer.syncDeobfAliases(
                            request.context().workspaceHash(), classes);
                }

                log.debug("jadx decompile OK: {} ({}ms, classes={}, deps={}, chars={})",
                        inputPlan.targetType(), elapsed, inputPlan.totalClasses(),
                        inputPlan.dependencyClasses(), source.length());
                return new JadxDecompilerResult(source, JadxResultStatus.OK,
                        new JadxDiagnostic(JadxResultStatus.OK, "OK", inputPlan.targetType(), elapsed));
            }
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            String message = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            if (isInterruptRelated(e)) {
                throw new java.util.concurrent.CancellationException("jadx cancelled: " + typeName);
            } else {
                log.error("jadx decompile exception: {} ({}ms): {}", typeName, elapsed, message, e);
            }
            return new JadxDecompilerResult(null, JadxResultStatus.EXCEPTION,
                    new JadxDiagnostic(JadxResultStatus.EXCEPTION,
                            sanitize(message), typeName.isBlank() ? null : typeName, elapsed));
        }
    }

    // 只统计目标输出包含的类, 不因其他依赖的错误拒绝完整结果.
    private static boolean hasErrors(JavaClass target) {
        var root = target.getClassNode().getTopParentClass();
        var classes = new HashSet<ClassNode>();
        classes.add(root);
        root.getInnerAndInlinedClassesRecursive(classes);
        return classes.stream().anyMatch(cls -> cls.contains(AType.JADX_ERROR)
                || cls.getMethods().stream().anyMatch(method -> method.contains(AType.JADX_ERROR))
                || cls.getFields().stream().anyMatch(field -> field.contains(AType.JADX_ERROR)));
    }
}
