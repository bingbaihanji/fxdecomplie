package com.bingbaihanji.soka.service.decompile;

import com.bingbaihanji.soka.config.AppConfig;
import com.bingbaihanji.soka.decompiler.BdecDecompiler;
import com.bingbaihanji.soka.decompiler.DecompileOutcome;
import com.bingbaihanji.soka.api.decompiler.DecompilerExtension;
import com.bingbaihanji.soka.api.decompiler.DecompilerContext;
import com.bingbaihanji.soka.decompiler.DecompilerFactory;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.model.comment.CommentScope;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.rename.RenameService;
import com.bingbaihanji.soka.service.comment.CommentExportDecorator;
import com.bingbaihanji.soka.config.DecompilerOptions;
import com.bingbaihanji.soka.service.archive.WorkspaceByteReader;
import com.bingbaihanji.soka.service.cache.CacheKeys;
import com.bingbaihanji.soka.api.util.ClassNameUtil;
import com.bingbaihanji.soka.service.cache.CodeCacheKey;
import com.bingbaihanji.soka.service.cache.CodeCacheScope;
import com.bingbaihanji.soka.service.cache.DecompileCacheService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;

/**
 * 类源码加载服务:读取字节,选择引擎,查询 L2/L3,反编译,应用重命名与注释.
 *
 * <p>UI 的 {@code ClassTabOpener} 与 MCP 的源码工具共用此服务,
 * 保证缓存键,引擎回退和展示语义一致.</p>
 *
 * @author bingbaihanji
 */
public final class ClassSourceService {

    private static final Logger log = LoggerFactory.getLogger(ClassSourceService.class);

    private final AppConfig config;

    private final DecompileCacheService cache;

    public ClassSourceService(AppConfig config, DecompileCacheService cache) {
        this.config = Objects.requireNonNull(config, "config");
        this.cache = Objects.requireNonNull(cache, "cache");
    }

    /**
     * 选择实际引擎;JD-Core 对 Java 21+ 的 class 回退到 Vineflower.
     *
     * @param classBytes    类字节
     * @param requestedEngine 请求引擎
     * @return 实际引擎
     */
    public static DecompilerTypeEnum effectiveEngine(byte[] classBytes,
                                                     DecompilerTypeEnum requestedEngine) {
        DecompilerTypeEnum resolved = DecompilerFactory.resolveAvailable(requestedEngine);
        // 保留未声明版本能力的旧 JD 插件兼容规则.
        int maxVersion = DecompilerFactory.extensionFor(resolved).map(DecompilerExtension::maxClassVersion)
                .orElse(Integer.MAX_VALUE);
        if (maxVersion == Integer.MAX_VALUE && (resolved.matchesName("JD-Core") || resolved.matchesName("jd"))) {
            maxVersion = 64;
        }
        int version = classMajorVersion(classBytes);
        if (version > maxVersion) {
            return DecompilerFactory.findByName("vineflower")
                    .filter(type -> !type.equals(resolved))
                    .filter(type -> DecompilerFactory.extensionFor(type).map(DecompilerExtension::maxClassVersion)
                            .orElse(Integer.MAX_VALUE) >= version)
                    .orElse(DecompilerTypeEnum.BDEC);
        }
        return resolved;
    }

    private static int classMajorVersion(byte[] bytes) {
        if (bytes == null || bytes.length < 8) {
            return -1;
        }
        return ((bytes[6] & 0xFF) << 8) | (bytes[7] & 0xFF);
    }

    /** 只在 Android 工作区的后台加载路径探测原生能力. 不按插件名称猜测. */
    public static boolean usesDex(Workspace workspace, DecompilerTypeEnum engine) {
        return workspace != null && workspace.kind().isAndroid() && DecompilerFactory.supportsNativeDex(engine);
    }

    /** 命中缓存时直接返回;未命中时反编译并回填缓存. */
    public ClassSourceResult load(ClassSourceRequest request) {
        return loadInternal(request, false, false);
    }

    /** 跳过 L2/L3 读取,反编译成功后回填缓存. */
    public ClassSourceResult reload(ClassSourceRequest request) {
        return loadInternal(request, true, false);
    }

    /** 仅执行指定引擎, 不读写缓存也不触发兼容回退 */
    public ClassSourceResult loadStrict(ClassSourceRequest request) {
        return loadInternal(request, true, true);
    }

    // 合并浏览, 刷新和严格对比的公共加载过程.
    private ClassSourceResult loadInternal(ClassSourceRequest request, boolean bypassCache, boolean strict) {
        Workspace workspace = request.workspace();
        if (workspace.isClosed()) {
            throw new IllegalStateException("工作区已关闭: " + workspace.getName());
        }
        var dex = usesDex(workspace, request.engine()) ? workspace.dexInput(request.fullPath()).orElse(null) : null;
        byte[] classBytes = request.classBytes();
        if (classBytes == null && dex == null) {
            classBytes = readBytes(workspace, request.fullPath());
        }
        if (dex == null && (classBytes == null || classBytes.length == 0)) {
            throw new IllegalArgumentException("无法读取类字节: " + request.fullPath());
        }
        String internalName = ClassNameUtil.normalizeInternalName(request.fullPath());
        // 使用已加载插件的名称和版本. 未安装的插件参数不能泄漏到 bdec.
        var installed = DecompilerFactory.findByName(request.engine() == null ? null : request.engine().name());
        DecompilerTypeEnum engine = strict || dex != null
                ? installed.orElseThrow(() -> new IllegalArgumentException("引擎不可用: " + request.engine()))
                : effectiveEngine(classBytes, request.engine());
        Map<String, String> options = DecompilerOptions.merge(config, engine,
                request.engine() == null || engine.equals(installed.orElse(null)) ? request.optionOverrides() : Map.of());
        CodeCacheKey cacheKey = dex == null
                ? CacheKeys.forClass(workspace, classBytes, internalName, engine, options)
                : CacheKeys.forDex(workspace, dex.sha256(), internalName, engine, options);
        if (bypassCache && !strict) {
            cache.invalidate(cacheKey, CodeCacheScope.CLASS);
            if (workspace.kind().isAndroid() && DecompilerTypeEnum.BDEC.equals(engine)) {
                BdecDecompiler.invalidate(workspace);
            }
        }
        String rawSource = bypassCache ? null : cache.load(cacheKey).orElse(null);
        boolean cacheHit = rawSource != null && !DecompilerRunner.isFailureOutput(rawSource);
        if (!request.active().getAsBoolean()) {
            throw new java.util.concurrent.CancellationException("反编译请求已被替换");
        }
        boolean failure = false;
        boolean nativeDex = dex != null;
        boolean fallback = request.engine() != null && !engine.equals(installed.orElse(null));
        if (!cacheHit) {
            Thread.interrupted();
            DecompilerContext context = DecompilerRunner.contextForWorkspace(workspace, options, !strict);
            DecompileOutcome outcome = DecompilerRunner.run(request.fullPath(), classBytes, engine, context,
                    request.active(), request.timeoutSeconds(), true, strict, dex);
            if (workspace.isClosed() || !request.active().getAsBoolean()) {
                throw new java.util.concurrent.CancellationException("反编译请求已被替换");
            }
            rawSource = outcome.text();
            failure = outcome.isFailure();
            if (outcome instanceof DecompileOutcome.Success success && success.fallback()) {
                nativeDex = false;
                fallback = true;
            }
            // 外部库在排队或验证期间被替换时, 不将新结果写入旧的依赖键.
            if (!strict && outcome.cacheable() && engine.equals(outcome.engine())
                    && (dex == null || !DecompilerTypeEnum.BDEC.equals(engine)
                    || cacheKey.equals(CacheKeys.forDex(workspace, dex.sha256(), internalName, engine, options)))) {
                cache.save(cacheKey, rawSource);
            }
            if (!engine.equals(outcome.engine())) {
                engine = outcome.engine();
                options = Map.of();
            }
        }
        String workspaceHash = CommentScope.workspaceHash(workspace);
        String source = !failure && request.applyRenames()
                ? RenameService.applyRenames(rawSource, workspaceHash, internalName, engine)
                : rawSource;
        if (request.includeComments() && !failure) {
            CommentScope scope = new CommentScope(workspaceHash,
                    DecompilerOptions.hash(options));
            source = CommentExportDecorator.applyForClass(source, request.fullPath(), scope);
        }
        String displayName = RenameService.displayClassName(internalName, workspaceHash);
        log.debug("类源码加载完成: {} engine={}, cacheHit={}, failure={}",
                internalName, engine, cacheHit, failure);
        return new ClassSourceResult(source, engine, cacheHit, failure,
                displayName, workspaceHash, options, nativeDex, fallback);
    }

    private byte[] readBytes(Workspace workspace, String fullPath) {
        try {
            FileTreeNode node = workspace.findNodeByPath(fullPath);
            if (node != null) {
                return WorkspaceByteReader.readNodeBytes(workspace, node, true);
            }
            return WorkspaceByteReader.readClassBytes(workspace, fullPath, true);
        } catch (IOException e) {
            log.debug("读取类字节失败: {}", fullPath, e);
            return null;
        }
    }
}
