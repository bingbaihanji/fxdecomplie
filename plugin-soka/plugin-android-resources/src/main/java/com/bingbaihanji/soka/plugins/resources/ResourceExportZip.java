package com.bingbaihanji.soka.plugins.resources;

import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.ApkLimits;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 按未压缩字节计费的条目输出流, 关闭文本或 JSON 写入器不关闭外层 ZIP. */
final class ResourceExportZip extends OutputStream {
    // 限制中央目录常驻内存, 不让大量长文件名绕过内容限额.
    private static final int MAX_NAME_BYTES = 16 * 1024 * 1024;
    // 拒绝路径分隔符, 控制字符, Windows 盘符和设备名.
    private static final Pattern UNSAFE = Pattern.compile(
            "[\\p{Cc}\\p{Cs}\\\\/:*?\"<>|]|[. ]$|(?i)^(?:con|prn|aux|nul|com[0-9¹²³]|lpt[0-9¹²³]) *(?:\\.|$)");
    // 工作区关闭和线程中断均取消本次导出.
    private final Workspace workspace;
    // 外层归档由调用方统一关闭.
    private final ZipOutputStream zip;
    // 同时防止大小写不敏感的文件系统将不同条目解压到同一位置.
    private final TreeSet<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    // 已用文件名预算.
    private int nameBytes;
    // 冲突路径使用全局递增目录, 避免反复探测相同的后缀.
    private int duplicate;
    // 当前条目的未压缩大小.
    private long entryBytes;
    // 整个归档的未压缩大小.
    private long totalBytes;

    // 绑定本次导出的归档和工作区.
    ResourceExportZip(Workspace workspace, ZipOutputStream zip) {
        this.workspace = workspace;
        this.zip = zip;
    }

    // 在工作区读取和条目写入之间保留中断标志.
    static void check(Workspace workspace) throws IOException {
        if (Thread.currentThread().isInterrupted() || workspace.isClosed()) {
            throw new InterruptedIOException("资源导出已取消或工作区已关闭");
        }
    }

    // 检查单个路径段, 禁止配置或包名注入额外目录.
    static String segment(String value) throws IOException {
        if (value.isBlank() || value.length() > 255 || UNSAFE.matcher(value).find()
                || value.getBytes(StandardCharsets.UTF_8).length > 255) {
            throw new IOException("资源导出路径段不安全或过长");
        }
        return value;
    }

    // 校验后才允许将资源表中的路径交给工作区查找.
    static void validate(String path) throws IOException {
        if (path.length() > 1024) {
            throw new IOException("资源导出路径过长");
        }
        for (String part : path.split("/", -1)) {
            segment(part);
        }
    }

    // 开始下一条目, 返回冲突消解后的实际名称供索引记录.
    String begin(String path) throws IOException {
        check(workspace);
        validate(path);
        if (names.size() >= ApkLimits.MAX_ZIP_ENTRIES) {
            throw new IOException("资源导出条目数超过限额");
        }
        String name = Normalizer.normalize(path, Normalizer.Form.NFC);
        int offset = name.indexOf('/') + 1;
        String folder = name.substring(0, offset);
        String relative = name.substring(offset);
        while (conflicts(name)) {
            name = folder + "_duplicate-" + (++duplicate) + "/" + relative;
        }
        nameBytes += name.getBytes(StandardCharsets.UTF_8).length;
        if (nameBytes > MAX_NAME_BYTES) {
            throw new IOException("资源导出文件名总长度超过限额");
        }
        names.add(name);
        zip.putNextEntry(new ZipEntry(name));
        entryBytes = 0;
        return name;
    }

    // 文件和目录同名也会导致解压覆盖, 需同时检查祖先和后代.
    private boolean conflicts(String name) {
        for (int i = name.indexOf('/'); i >= 0; i = name.indexOf('/', i + 1)) {
            if (names.contains(name.substring(0, i))) {
                return true;
            }
        }
        String prefix = name + "/";
        String next = names.ceiling(prefix);
        return names.contains(name) || next != null && next.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    // 为当前条目创建独立的 UTF-8 编码器.
    Writer writer() {
        return new BufferedWriter(new OutputStreamWriter(this, StandardCharsets.UTF_8));
    }

    /** 单字节写入也必须通过同一限额检查. */
    @Override
    public void write(int value) throws IOException {
        write(new byte[]{(byte) value});
    }

    /** 按实际字节限制所有条目, 大文件分块写以响应中断. */
    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
        if (length > ApkLimits.MAX_RESOURCE_BYTES - entryBytes || length > ApkLimits.MAX_TOTAL_BYTES - totalBytes) {
            throw new IOException("资源导出大小超过限额");
        }
        entryBytes += length;
        totalBytes += length;
        while (length > 0) {
            check(workspace);
            int count = Math.min(length, 64 * 1024);
            zip.write(bytes, offset, count);
            offset += count;
            length -= count;
        }
    }
}
