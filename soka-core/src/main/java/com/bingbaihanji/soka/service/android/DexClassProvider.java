package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.MemberIndexEntry;
import com.bingbaihanji.soka.model.android.DexClassInfo;
import com.bingbaihanji.soka.model.android.DexInfo;
import com.bingbaihanji.soka.util.io.ByteUtils;
import com.bingbaihanji.soka.api.util.ClassNameUtil;
import com.googlecode.d2j.node.DexClassNode;
import com.googlecode.d2j.node.DexFieldNode;
import com.googlecode.d2j.node.DexFileNode;
import com.googlecode.d2j.node.DexMethodNode;
import com.googlecode.d2j.reader.DexFileReader;
import com.googlecode.d2j.smali.BaksmaliDumper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * APK/DEX 的类元数据与按需 class 字节提供者.
 *
 * @author bingbaihanji
 */
public final class DexClassProvider implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DexClassProvider.class);

    private static final int READ_FLAGS = DexFileReader.SKIP_CODE
            | DexFileReader.SKIP_DEBUG
            | DexFileReader.SKIP_ANNOTATION
            | DexFileReader.SKIP_FIELD_CONSTANT
            | DexFileReader.IGNORE_READ_EXCEPTION;

    private final String workspaceId;

    private final DexConversionService conversionService = new DexConversionService();

    private final Map<String, DexClassInfo> classes = new LinkedHashMap<>();

    private final Map<String, DexSource> classSources = new ConcurrentHashMap<>();

    // 每份 DEX 有独立身份, 可供原生引擎在当前工作区内复用解析索引.
    private final Map<DexSource, DexDecompiler.Input> nativeInputs = new ConcurrentHashMap<>();

    private final List<DexInfo> dexInfos = new ArrayList<>();

    private final List<String> duplicateClasses = new ArrayList<>();

    private final List<String> warnings = new ArrayList<>();

    private final Map<String, DexConversion> conversions = new ConcurrentHashMap<>();

    // 在 ZIP 条目索引构建期间也允许关闭工作区, 先释放句柄再删除临时包.
    private final Set<ZipFile> opening = new HashSet<>();

    private final Map<String, Object> conversionLocks = new ConcurrentHashMap<>();

    private final Set<DexSource> dexSources = new HashSet<>();

    private volatile boolean closed;

    public DexClassProvider(String workspaceId, List<DexInput> inputs) {
        this.workspaceId = workspaceId == null ? "" : workspaceId;
        for (DexInput input : inputs == null ? List.<DexInput>of() : inputs) {
            loadDex(input);
        }
    }

    private void loadDex(DexInput input) {
        if (input.size() > ApkLimits.MAX_DEX_BYTES) {
            warnings.add("DEX 超过限额，已跳过: " + input.entryName());
            return;
        }
        try {
            byte[] bytes = input.source().read();
            if (bytes.length > ApkLimits.MAX_DEX_BYTES) {
                warnings.add("DEX 实际大小超过限额，已跳过: " + input.entryName());
                return;
            }
            String sha256 = ByteUtils.sha256Hex(bytes);
            DexFileReader reader = new DexFileReader(bytes);
            DexFileNode fileNode = new DexFileNode();
            reader.accept(fileNode, READ_FLAGS);
            // dex2jar 返回的是三个 ASCII 字节打包的整数, UI/MCP 需要十进制版本号.
            int version = Integer.parseInt(new String(bytes, 4, 3, StandardCharsets.US_ASCII));
            DexSource source = new DexSource(input, sha256, version, fileNode.clzs.size());
            dexSources.add(source);
            dexInfos.add(new DexInfo(input.entryName(), version,
                    fileNode.clzs.size(), bytes.length, sha256));
            for (DexClassNode classNode : fileNode.clzs) {
                indexClass(source, classNode);
            }
        } catch (Exception e) {
            warnings.add("DEX 解析失败，已跳过: " + input.entryName());
            log.warn("解析 DEX 失败: {}", input.entryName(), e);
        }
    }

    private void indexClass(DexSource source, DexClassNode classNode) {
        String internalName = internalName(classNode.className);
        if (internalName.isBlank()) {
            return;
        }
        String fullPath = internalName + ".class";
        if (classes.containsKey(internalName)) {
            if (duplicateClasses.size() < 5000 && !duplicateClasses.contains(internalName)) {
                duplicateClasses.add(internalName);
            }
            return;
        }
        List<Integer> methodAccess = new ArrayList<>();
        List<MemberIndexEntry> methods = new ArrayList<>();
        if (classNode.methods != null) {
            for (DexMethodNode methodNode : classNode.methods) {
                if (methodNode.method != null) {
                    methodAccess.add(methodNode.access);
                    methods.add(new MemberIndexEntry(fullPath,
                            methodNode.method.getName(), methodNode.method.getDesc()));
                }
            }
        }
        List<Integer> fieldAccess = new ArrayList<>();
        List<MemberIndexEntry> fields = new ArrayList<>();
        if (classNode.fields != null) {
            for (DexFieldNode fieldNode : classNode.fields) {
                if (fieldNode.field != null) {
                    fieldAccess.add(fieldNode.access);
                    fields.add(new MemberIndexEntry(fullPath,
                            fieldNode.field.getName(), fieldNode.field.getType()));
                }
            }
        }
        List<String> interfaces = new ArrayList<>();
        if (classNode.interfaceNames != null) {
            for (String interfaceName : classNode.interfaceNames) {
                interfaces.add(internalName(interfaceName));
            }
        }
        DexClassInfo info = new DexClassInfo(internalName, fullPath,
                ClassNameUtil.simpleName(internalName), internalName(classNode.superClass),
                interfaces, methods, fields, source.input().entryName(), classNode.access, methodAccess, fieldAccess);
        classes.put(internalName, info);
        classSources.put(internalName, source);
    }

    public List<DexClassInfo> classes() {
        return List.copyOf(classes.values());
    }

    public List<DexInfo> dexInfos() {
        return List.copyOf(dexInfos);
    }

    public List<String> duplicateClasses() {
        return List.copyOf(duplicateClasses);
    }

    public List<String> warnings() {
        return List.copyOf(warnings);
    }

    public FileTreeNode.ByteLoader loaderFor(String internalName) {
        return () -> getClassBytes(internalName);
    }

    // 与 class 转换及 Smali 共用源文件摘要校验, 不允许插件重新选择归档条目.
    DexDecompiler.Input inputFor(String name) {
        DexSource source = classSources.get(name);
        if (source == null || closed) {
            return null;
        }
        return nativeInputs.computeIfAbsent(source, this::newNativeInput);
    }

    private DexDecompiler.Input newNativeInput(DexSource source) {
        return new DexDecompiler.Input(source.input().entryName(), source.sha256(), () -> {
            if (closed) {
                throw new IOException("DEX provider 已关闭");
            }
            return source.readVerified();
        });
    }

    /** 从原始 DEX 只解析所选类, 不依赖 dex2jar 转换是否成功. */
    public String readSmali(String internalName) throws IOException {
        String name = ClassNameUtil.normalizeInternalName(internalName);
        DexSource source = classSources.get(name);
        if (closed || source == null) {
            throw new IOException("DEX 类不可用: " + name);
        }
        try {
            DexFileReader reader = new DexFileReader(source.readVerified());
            String descriptor = "L" + name + ";";
            int index = reader.getClassNames().indexOf(descriptor);
            if (closed || index < 0 || Thread.currentThread().isInterrupted()) {
                throw new IOException("DEX 类不可用: " + name);
            }
            DexFileNode file = new DexFileNode();
            reader.accept(file, index, 0);
            if (file.clzs.size() != 1 || !descriptor.equals(file.clzs.getFirst().className)) {
                throw new IOException("DEX 类名不匹配: " + name);
            }
            StringWriter text = new StringWriter();
            try (BufferedWriter out = new BufferedWriter(text)) {
                new BaksmaliDumper().baksmaliClass(file.clzs.getFirst(), out);
            }
            return text.toString();
        } catch (RuntimeException e) {
            throw new IOException("DEX 反汇编失败: " + name, e);
        }
    }

    /** 按类内部名读取转换后的 class 字节;对应 DEX 未转换时会等待单飞转换. */
    public byte[] getClassBytes(String internalName) throws IOException {
        if (closed) {
            throw new IOException("DEX provider 已关闭");
        }
        DexSource source = classSources.get(internalName);
        String name = internalName;
        if (source == null) {
            name = ClassNameUtil.normalizeInternalName(internalName);
            source = classSources.get(name);
        }
        if (source == null) {
            throw new IOException("DEX 中不存在类: " + internalName);
        }
        DexConversion conversion = conversionFor(source);
        if (closed) {
            closeQuietly(conversion.zip());
            throw new IOException("DEX provider 已关闭");
        }
        conversionService.checkClass(workspaceId, source, name);
        String entryName = conversion.entryNames.get(name);
        if (entryName == null) {
            throw new IOException("转换后的 class 缺失: " + name);
        }
        try {
            ZipEntry entry = conversion.zip.getEntry(entryName);
            if (entry == null) {
                throw new IOException("转换后的 class 条目缺失: " + entryName);
            }
            try (InputStream in = conversion.zip.getInputStream(entry)) {
                return in.readAllBytes();
            }
        } catch (IllegalStateException e) {
            throw new IOException("DEX 转换 ZIP 已关闭: " + name, e);
        }
    }

    /** 转换过程中产生的警告, 独立于加载时的静态 APK 摘要. */
    public List<String> conversionWarnings() {
        return conversionService.warnings();
    }

    public void prefetchAll() {
        for (DexSource source : dexSources) {
            conversionService.prefetch(workspaceId, source);
        }
    }

    private DexConversion conversionFor(DexSource source) throws IOException {
        DexConversion existing = conversions.get(source.sha256());
        if (existing != null) {
            return existing;
        }
        Object lock = conversionLocks.computeIfAbsent(source.sha256(), key -> new Object());
        synchronized (lock) {
            existing = conversions.get(source.sha256());
            if (existing != null) {
                return existing;
            }
            DexConversion created = openConversion(source);
            synchronized (this) {
                opening.remove(created.zip());
                if (closed) {
                    closeQuietly(created.zip());
                    throw new IOException("DEX provider 已关闭");
                }
                conversions.put(source.sha256(), created);
                return created;
            }
        }
    }

    private DexConversion openConversion(DexSource source) throws IOException {
        var path = conversionService.convert(workspaceId, source);
        ZipFile zip;
        synchronized (this) {
            if (closed) {
                throw new IOException("DEX provider 已关闭");
            }
            zip = new ZipFile(path.toFile());
            opening.add(zip);
        }
        try {
            Map<String, String> entryNames = new HashMap<>();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!entry.isDirectory() && name.endsWith(".class")) {
                    entryNames.put(name.substring(0, name.length() - 6), name);
                }
            }
            return new DexConversion(zip, entryNames);
        } catch (RuntimeException e) {
            synchronized (this) {
                opening.remove(zip);
                closeQuietly(zip);
            }
            throw new IOException("DEX 转换 ZIP 不可用", e);
        }
    }

    private static String internalName(String descriptor) {
        if (descriptor == null || descriptor.isBlank()) {
            return "";
        }
        if (descriptor.startsWith("L") && descriptor.endsWith(";")) {
            return descriptor.substring(1, descriptor.length() - 1);
        }
        return descriptor;
    }

    @Override
    public synchronized void close() {
        closed = true;
        opening.forEach(DexClassProvider::closeQuietly);
        opening.clear();
        for (DexConversion conversion : conversions.values()) {
            closeQuietly(conversion.zip());
        }
        conversionService.close();
        conversions.clear();
        conversionLocks.clear();
        classes.clear();
        classSources.clear();
        nativeInputs.clear();
        dexSources.clear();
        dexInfos.clear();
        duplicateClasses.clear();
        warnings.clear();
    }

    private static void closeQuietly(ZipFile zip) {
        try {
            zip.close();
        } catch (IOException e) {
            log.debug("关闭 DEX 转换 ZIP 失败", e);
        }
    }

    private record DexConversion(ZipFile zip, Map<String, String> entryNames) {
    }
}
