package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.api.android.AndroidResources.Entry;
import com.bingbaihanji.soka.api.android.AndroidResources.Table;
import com.bingbaihanji.soka.api.android.AndroidResources.Usage;
import com.bingbaihanji.soka.api.decompiler.ApkManifestDecoder;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.plugin.SokaPlugins;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** 按工作区实例共享插件会话. 同路径文件重开不能继承旧资源编号. */
public final class AndroidResourceService {
    // Workspace.equals 按源路径比较, 此处必须使用对象身份.
    private static final Map<Workspace, AndroidResourceProvider.Session> SESSIONS =
            Collections.synchronizedMap(new IdentityHashMap<>());

    // 禁止实例化.
    private AndroidResourceService() {
        throw new AssertionError();
    }

    // 只在打开 APK 的后台线程读取一次, 清单和后续资源解码使用同一份表.
    static AndroidResourceProvider.Session open(ApkArchive archive, List<String> warnings) {
        var provider = SokaPlugins.firstExtension(AndroidResourceProvider.class);
        if (provider.isEmpty()) {
            return null;
        }
        try {
            byte[] arsc = archive.entry("resources.arsc") == null ? new byte[0]
                    : archive.read("resources.arsc", ApkLimits.MAX_RESOURCE_BYTES);
            return provider.get().open(arsc);
        } catch (IOException | RuntimeException failure) {
            warnings.add("resources.arsc: " + failure.getMessage());
            return null;
        }
    }

    // 资源插件失败后继续尝试旧清单插件, 最后保留原始字节.
    static String manifest(File apk, ApkArchive archive, AndroidResourceProvider.Session session,
                           List<String> warnings) {
        String path = "AndroidManifest.xml";
        if (session != null) {
            try {
                return session.xml(archive.read(path, ApkLimits.MAX_MANIFEST_BYTES));
            } catch (IOException | RuntimeException failure) {
                warnings.add(path + ": " + failure.getMessage());
            }
        }
        for (var decoder : SokaPlugins.extensions(ApkManifestDecoder.class)) {
            try {
                String xml = decoder.decode(apk);
                if (xml != null && !xml.isBlank() && xml.length() <= ApkLimits.MAX_RESOURCE_BYTES) {
                    return xml;
                }
            } catch (IOException | RuntimeException failure) {
                warnings.add(path + ": " + failure.getMessage());
            }
        }
        warnings.add("AndroidManifest.xml 无可用解码结果");
        return null;
    }

    // 在加载成功后注册, 关闭工作区立即移除, 不持有关闭的归档.
    static void attach(Workspace workspace, AndroidResourceProvider.Session session) {
        // 缺少表时仍可用平台符号解码清单, 但不对编辑器和 MCP 声明可查询的资源表.
        if (session != null && !session.entries().isEmpty()) {
            SESSIONS.put(workspace, session);
            workspace.registerCloseable(() -> SESSIONS.remove(workspace));
        }
    }

    /** 仅检查当前工作区能力, 不触发磁盘访问. */
    public static boolean available(Workspace workspace) {
        return workspace != null && !workspace.isClosed() && SESSIONS.containsKey(workspace);
    }

    /** 判断表中的真实文件类型, 不触发 I/O. */
    public static boolean hasFileType(Workspace workspace, String path, String type) {
        var session = SESSIONS.get(workspace);
        return session != null && !workspace.isClosed() && session.hasFileType(path, type);
    }

    /** 查询当前工作区的只读表. */
    public static Table table(Workspace workspace) throws IOException {
        return session(workspace);
    }

    /** 查询一个编号的引用位置, 需在后台线程调用. */
    public static List<Usage> usages(Workspace workspace, int id) throws IOException {
        return session(workspace).usages(workspace, id);
    }

    /** 将调用方选择的资源及引用导出到归档. */
    public static void export(Workspace workspace, List<Entry> entries, List<Usage> usages, Path target)
            throws IOException {
        session(workspace).export(workspace, entries, usages, target);
    }

    // 关闭后拒绝查询, 不重新打开同路径 APK.
    private static AndroidResourceProvider.Session session(Workspace workspace) throws IOException {
        var session = SESSIONS.get(workspace);
        if (session == null || workspace.isClosed()) {
            throw new IOException("当前工作区没有可用的安卓资源表");
        }
        return session;
    }
}
