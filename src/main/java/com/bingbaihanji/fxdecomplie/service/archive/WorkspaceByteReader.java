package com.bingbaihanji.fxdecomplie.service.archive;

import com.bingbaihanji.fxdecomplie.model.workspace.FileTreeNode;
import com.bingbaihanji.fxdecomplie.model.workspace.Workspace;
import com.bingbaihanji.fxdecomplie.service.archive.SharedArchiveAccess;
import com.bingbaihanji.fxdecomplie.service.archive.WorkspaceArchiveRegistry;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * 单文件字节读取工具
 *
 * <p>用户打开当前 class 时不应排队等待完整索引读取归档输入通过工作区级共享归档句柄
 * 读取目标 entry,避免每次读取都重新打开 ZipFile</p>
 *
 * @author bingbaihanji
 * @date 2026-07-07
 */
public final class WorkspaceByteReader {

    private WorkspaceByteReader() {
        throw new AssertionError("utility class");
    }

    /**
     * 读取节点的原始字节,优先使用节点缓存,其次按工作区类型(归档/目录)解析
     *
     * @param cacheNode 读取成功后是否回存到节点缓存
     */
    public static byte[] readNodeBytes(Workspace workspace, FileTreeNode node, boolean cacheNode)
            throws IOException {
        if (node == null) {
            return null;
        }
        byte[] cached = node.getCachedBytes();
        if (cached != null) {
            return cached;
        }

        if (workspace != null && workspace.isArchive()) {
            byte[] bytes = node.hasByteSource()
                    ? node.resolveBytes()
                    : readArchiveEntry(workspace, node.getFullPath());
            if (cacheNode && bytes != null) {
                node.setCachedBytes(bytes);
            }
            return bytes;
        }

        byte[] bytes = node.resolveBytes();
        if (cacheNode && bytes != null) {
            node.setCachedBytes(bytes);
        }
        return bytes;
    }

    /**
     * 按内部名查找类的字节码,顺序尝试:节点树查找 归档 entry 磁盘文件
     *
     * @param cacheNode 读取成功后是否回存到节点缓存
     */
    public static byte[] readClassBytes(Workspace workspace, String internalName, boolean cacheNode)
            throws IOException {
        if (workspace == null || internalName == null || internalName.isBlank()) {
            return null;
        }
        String path = normalizeClassPath(internalName);
        FileTreeNode node = workspace.findNodeByPath(path);
        if (node != null) {
            return readNodeBytes(workspace, node, cacheNode);
        }

        if (workspace.isArchive()) {
            return readArchiveEntry(workspace, path);
        }

        File source = workspace.getSourceFile();
        if (source.isDirectory()) {
            File file = new File(source, path);
            return file.isFile() ? Files.readAllBytes(file.toPath()) : null;
        }
        if (source.isFile() && source.getName().equals(new File(path).getName())) {
            return Files.readAllBytes(source.toPath());
        }
        return null;
    }

    /** 从工作区共享归档中读取指定 entry 的字节 */
    private static byte[] readArchiveEntry(Workspace workspace, String entryPath) throws IOException {
        if (workspace == null || entryPath == null || entryPath.isBlank()) {
            return null;
        }
        SharedArchiveAccess archive = WorkspaceArchiveRegistry.get(workspace);
        return archive == null ? null : archive.read(entryPath);
    }

    /** 将内部名统一为以 .class 结尾的标准路径格式 */
    private static String normalizeClassPath(String internalName) {
        String normalized = internalName.replace('\\', '/');
        return normalized.endsWith(".class") ? normalized : normalized + ".class";
    }
}
