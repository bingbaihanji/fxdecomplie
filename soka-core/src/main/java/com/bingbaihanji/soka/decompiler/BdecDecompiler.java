package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.soka.api.decompiler.Decompiler;
import com.bingbaihanji.soka.api.decompiler.DecompilerContext;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;

import com.bingbaihanji.bdec.BdecConfig;
import com.bingbaihanji.bdec.BdecEngine;
import com.bingbaihanji.bdec.BdecResult;
import com.bingbaihanji.bdec.decompiler.diagnostic.DiagnosticLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * bdec 反编译引擎适配器
 *
 * <p>桥接 Soka {@link Decompiler} 接口与 bdec 的 {@link BdecEngine}.
 * 依赖类字节码通过 Soka {@link DecompilerContext} 解析.</p>
 *
 * @author bingbaihanji
 * @date 2026-08-17
 */
public final class BdecDecompiler implements Decompiler {

    // 引擎诊断不再被空监听器丢弃.
    private static final Logger log = LoggerFactory.getLogger(BdecDecompiler.class);

    // 保持字符串接口的错误头兼容.
    private static String failureOutput(String typeName, String reason) {
        return "// Bdec Error: " + typeName + "\n// "
                + (reason == null || reason.isBlank() ? "未知错误" : reason);
    }

    @Override
    public String decompile(String classFilePath, byte[] classBytes) {
        return decompileType(DecompilerContext.normalizeInternalName(classFilePath),
                classBytes, DecompilerContext.EMPTY);
    }

    @Override
    public String decompileType(String typeName, byte[] classBytes) {
        return decompileType(typeName, classBytes, DecompilerContext.EMPTY);
    }

    @Override
    public String decompile(String classFilePath, byte[] classBytes,
                            DecompilerContext context) {
        return decompileType(DecompilerContext.normalizeInternalName(classFilePath),
                classBytes, context);
    }

    @Override
    public String decompileType(String typeName, byte[] classBytes,
                                DecompilerContext context) {
        if (classBytes == null) {
            return failureOutput(typeName, "类字节码为空");
        }
        try {
            BdecConfig config = BdecConfig.builder().build();
            // 桥接依赖解析: Soka context → bdec classByteLoader
            var bdecCtx = new com.bingbaihanji.bdec.DecompileContext(
                    config, internalName -> context.getClassBytes(internalName));
            // 只把实际缺失的方法标为不完整. SSA 优化回退等普通警告不应触发整类回退.
            List<String> missing = new ArrayList<>();
            BdecResult result = new BdecEngine(config, diagnostic -> {
                if (diagnostic.level() == DiagnosticLevel.ERROR) {
                    String member = diagnostic.methodName() == null ? "" : "#" + diagnostic.methodName();
                    missing.add((diagnostic.className() + member).replaceAll("[\\r\\n]", " "));
                }
                if (diagnostic.level() != DiagnosticLevel.INFO) {
                    log.debug("bdec {} {} {}: {}", diagnostic.phase(), diagnostic.className(),
                            diagnostic.methodName(), diagnostic.message());
                }
            }).decompile(typeName, classBytes, bdecCtx);
            if (!result.success()) {
                Throwable cause = result.cause();
                String reason = cause != null && cause.getMessage() != null
                        ? cause.getMessage() : "反编译失败";
                return failureOutput(typeName, reason);
            }
            if (!missing.isEmpty()) {
                return "// Bdec partial: " + String.join(", ", missing) + "\n" + result.decompiledCode();
            }
            return result.decompiledCode();
        } catch (Exception e) {
            String reason = e.getMessage() != null ? e.getMessage()
                    : e.getClass().getSimpleName();
            return failureOutput(typeName, reason);
        }
    }

    @Override
    public DecompilerTypeEnum getType() {
        return DecompilerTypeEnum.BDEC;
    }

    @Override
    public String getName() {
        return "bdec";
    }
}
