package com.bingbaihanji.fxdecomplie.service.archive;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 工作区级共享归档读取入口
 *
 * <p>整个工作区复用同一个 {@link ZipFile},避免每次读取归档条目都重新打开归档.
 * 读取使用读锁,{@link #close()} 使用写锁,保证关闭不会与读取并发执行;
 * 读取大条目期间 close 等待属于预期行为.</p>
 *
 * <p>支持嵌套归档路径 {@code a.jar:b.jar:entry} 的逐层解析.</p>
 *
 * @author bingbaihanji
 * @date 2026-11-29
 */
public final class SharedArchiveAccess implements AutoCloseable {

    private final ZipFile zipFile;

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    /** 是否已关闭,由读写锁保护 */
    private boolean closed;

    /**
     * 打开归档
     *
     * @param archive 归档文件
     * @throws IOException 归档无法打开
     */
    public SharedArchiveAccess(File archive) throws IOException {
        this.zipFile = new ZipFile(Objects.requireNonNull(archive, "archive"));
    }

    /**
     * 读取归档条目字节
     *
     * @param entryPath 归档内路径,嵌套归档以 {@code :} 分隔
     * @return 条目字节;路径为空或条目不存在/为目录时返回 null
     * @throws IOException 读取失败或归档已关闭
     */
    public byte[] read(String entryPath) throws IOException {
        if (entryPath == null || entryPath.isBlank()) {
            return null;
        }
        String normalized = entryPath.replace('\\', '/');
        String[] chain = normalized.split(":");
        lock.readLock().lock();
        try {
            if (closed) {
                throw new IOException("归档已关闭: " + zipFile.getName());
            }
            ZipEntry entry = zipFile.getEntry(chain[0]);
            if (entry == null || entry.isDirectory()) {
                return null;
            }
            byte[] bytes;
            try (InputStream in = zipFile.getInputStream(entry)) {
                bytes = in.readAllBytes();
            }
            for (int i = 1; i < chain.length; i++) {
                bytes = readNestedEntry(bytes, chain[i]);
                if (bytes == null) {
                    return null;
                }
            }
            return bytes;
        } finally {
            lock.readLock().unlock();
        }
    }

    /** 在内层归档字节中查找指定条目,保持与原有嵌套读取逻辑一致 */
    private static byte[] readNestedEntry(byte[] archiveBytes, String entryPath) throws IOException {
        if (archiveBytes == null || entryPath == null || entryPath.isBlank()) {
            return null;
        }
        try (JarInputStream in = new JarInputStream(new ByteArrayInputStream(archiveBytes))) {
            JarEntry entry;
            while ((entry = in.getNextJarEntry()) != null) {
                if (!entry.isDirectory() && entry.getName().equals(entryPath)) {
                    return in.readAllBytes();
                }
            }
        }
        return null;
    }

    /** 幂等关闭归档:写锁内置 closed 标记并关闭 ZipFile */
    @Override
    public void close() throws IOException {
        lock.writeLock().lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            zipFile.close();
        } finally {
            lock.writeLock().unlock();
        }
    }
}
