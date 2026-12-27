package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.soka.api.decompiler.Decompiler;
import com.bingbaihanji.soka.api.decompiler.DecompilerContext;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.api.decompiler.DexDecompiler;

import com.bingbaihanji.bdec.BdecConfig;
import com.bingbaihanji.bdec.BdecEngine;
import com.bingbaihanji.bdec.BdecResult;
import com.bingbaihanji.bdec.decompiler.diagnostic.DiagnosticLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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
            List<String> missing = new ArrayList<>();
            BdecResult result = run(typeName, classBytes, context, missing);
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

    // 普通浏览和位置查询使用同一管线与依赖加载策略.
    private static BdecResult run(String typeName, byte[] classBytes, DecompilerContext context, List<String> missing) {
        BdecConfig config = BdecConfig.builder().build();
        // 桥接依赖解析: Soka context → bdec classByteLoader
        var bdecCtx = new com.bingbaihanji.bdec.DecompileContext(
                config, name -> context.getClassBytes(name));
        // 报错的方法没有完整实现. SSA 优化回退等普通警告不应触发整类回退.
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
        // 不可归约图经上下文报告, 不经过错误监听器. 保留伪代码供查看, 避免缓存或用于精确定位.
        for (String warning : result.warnings()) {
            if (warning.startsWith("irreducible cfg: ")) {
                missing.add(warning.replaceAll("[\\r\\n]", " "));
            }
        }
        return result;
    }

    /** 在外层类的最终文本中查询原始方法, 允许匿名类内联和同一条指令多次发射. */
    public static Optional<DexDecompiler.SourceMap> sourceMap(String path, DecompilerContext context, String owner,
                                                             String key, Map<Integer, Integer> dexOffsets) {
        if (dexOffsets.isEmpty() || Thread.currentThread().isInterrupted()) {
            return Optional.empty();
        }
        String type = DecompilerContext.normalizeInternalName(path);
        byte[] bytes = context.getClassBytes(type);
        if (bytes == null) {
            return Optional.empty();
        }
        var missing = new ArrayList<String>();
        var result = run(type, bytes, context, missing);
        if (!result.success() || !missing.isEmpty()) {
            return Optional.empty();
        }
        var positions = new ArrayList<DexDecompiler.Position>();
        for (var position : result.positions()) {
            if (owner.equals(position.owner()) && key.equals(position.method())) {
                Integer offset = dexOffsets.get(position.offset());
                if (offset != null && position.line() > 0) {
                    positions.add(new DexDecompiler.Position(owner, key, offset, position.line() - 1));
                }
            }
        }
        // 同一条 DEX 调用可以同时生成 invoke 和 store, 同一源码行只保留一对位置.
        return positions.isEmpty() ? Optional.empty()
                : Optional.of(new DexDecompiler.SourceMap(result.decompiledCode(),
                        positions.stream().distinct().toList()));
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
