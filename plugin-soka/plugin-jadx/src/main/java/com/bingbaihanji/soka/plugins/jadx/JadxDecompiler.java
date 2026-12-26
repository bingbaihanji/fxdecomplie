package com.bingbaihanji.soka.plugins.jadx;

import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.api.decompiler.DecompilerContext;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import jadx.api.ICodeInfo;
import jadx.api.metadata.annotations.InsnCodeOffset;
import jadx.core.dex.nodes.MethodNode;

import java.lang.ref.SoftReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * jadx 反编译引擎适配器
 * <p>
 * 该类只保留 {@link DexDecompiler} 接口适配,实际项目状态 输入构建和移植内核调用由
 * {@link JadxDecompilerFacade} 管理
 *
 * @author bingbaihanji
 * @date 2026-07-11
 */
public class JadxDecompiler implements DexDecompiler {

    /** 本引擎的类型元数据(name/displayName/version 由引擎实现类自行维护). */
    public static final DecompilerTypeEnum TYPE =
            new DecompilerTypeEnum("jadx", "1.5.6");

    private final JadxDecompilerFacade facade = JadxDecompilerFacade.getInstance();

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
    public String decompile(String classFilePath, byte[] classBytes, DecompilerContext context) {
        return decompileType(DecompilerContext.normalizeInternalName(classFilePath),
                classBytes, context);
    }

    /**
     * 使用 jadx 引擎反编译指定类
     *
     * <p>核心流程:创建 jadx JadxDecompiler 实例,加载目标类字节码,
     * 调用 load() 初始化类层次图,然后通过 getCode() 获取反编译结果</p>
     *
     * @param typeName   类的内部名称(如 {@code com/example/MyClass})
     * @param classBytes 类的原始字节码
     * @param context    反编译上下文(可为 null,用于解析依赖类字节码)
     * @return 反编译后的 Java 源码字符串 异常时返回错误信息注释
     */
    @Override
    public String decompileType(String typeName, byte[] classBytes, DecompilerContext context) {
        return execute(typeName, classBytes, context, null);
    }

    /** DEX 和 class 共享并发许可, 只在获得许可后读取 DEX. */
    @Override
    public String decompileDex(String classFilePath, Input input, DecompilerContext context) {
        return execute(DecompilerContext.normalizeInternalName(classFilePath), null, context, input);
    }

    // 最近一次定位可供同一类的其他方法复用. 不缓存 DEX, 工作区, 输入回调或 JADX 模型.
    private volatile SoftReference<CachedMap> lastMap = new SoftReference<>(null);

    /** 以原始 DEX 指纹及引擎参数隔离, 使用方仍需校验显示源码与生成结果一致. */
    private record CachedMap(String digest, String type, String workspace,
                             Map<String, String> options, SourceMap map) { }

    /** 只在定位请求中提取位置, 使用与常规反编译相同的并发保护和选项. */
    @Override
    public Optional<SourceMap> sourceMap(String path, Input input, DecompilerContext context) {
        if (!JadxConcurrencyGuard.acquire()) {
            return Optional.empty();
        }
        try {
            var request = new JadxDecompilerRequest(path, path, null, context);
            String workspace = request.context().workspaceHash();
            var previous = lastMap.get();
            if (previous != null && previous.digest().equals(input.sha256())
                    && previous.type().equals(request.typeName()) && previous.workspace().equals(workspace)
                    && previous.options().equals(request.options())) {
                return Optional.of(previous.map());
            }
            var positions = new ArrayList<Position>();
            var result = facade.decompileResult(request, input, info -> collectPositions(info, positions));
            if (!result.isSuccess() || Thread.currentThread().isInterrupted()) {
                return Optional.empty();
            }
            var map = new SourceMap(result.source(), positions);
            lastMap = new SoftReference<>(new CachedMap(input.sha256(), request.typeName(), workspace,
                    request.options(), map));
            return Optional.of(map);
        } finally {
            JadxConcurrencyGuard.release();
        }
    }

    // 按字符位置排序后单次扫描换行. 使用原始方法标识, 不把内联匿名类的指令归入外层方法.
    private static void collectPositions(ICodeInfo info, List<Position> positions) {
        var metadata = info.getCodeMetadata();
        String source = info.getCodeStr();
        int cursor = 0;
        int row = 0;
        var offsets = metadata.getAsMap().entrySet().stream()
                .filter(entry -> entry.getValue() instanceof InsnCodeOffset)
                .sorted(Map.Entry.comparingByKey()).toList();
        for (var entry : offsets) {
            int pos = entry.getKey();
            if (Thread.currentThread().isInterrupted() || pos >= source.length()) {
                break;
            }
            if (pos < 0 || !(metadata.getNodeAt(pos) instanceof MethodNode method)) {
                continue;
            }
            while (cursor < pos) {
                if (source.charAt(cursor++) == '\n') {
                    row++;
                }
            }
            var id = method.getMethodInfo();
            int offset = ((InsnCodeOffset) entry.getValue()).getOffset();
            positions.add(new Position(id.getDeclClass().getRawName().replace('.', '/'), id.getShortId(), offset, row));
        }
    }

    // 保留旧接口, 不把 DEX 伪装成 class 传给其他引擎.
    private String execute(String typeName, byte[] classBytes, DecompilerContext context, Input dex) {
        if (!JadxConcurrencyGuard.acquire()) {
            return "// jadx decompile failed: busy\n// Class: " + typeName;
        }
        try {
            return facade.decompile(new JadxDecompilerRequest(
                    DecompilerContext.normalizeInternalName(typeName),
                    typeName,
                    classBytes,
                    context), dex);
        } finally {
            JadxConcurrencyGuard.release();
        }
    }

    @Override
    public DecompilerTypeEnum getType() {
        return TYPE;
    }

    @Override
    public String getName() {
        return "jadx";
    }
}
