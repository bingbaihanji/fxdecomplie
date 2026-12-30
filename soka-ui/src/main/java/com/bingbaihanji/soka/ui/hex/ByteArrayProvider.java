package com.bingbaihanji.soka.ui.hex;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.WeakHashMap;

/** 字节数组的只读视图, 普通调用方传入的数组先复制 */
public class ByteArrayProvider implements HexDataProvider {
    private static final Map<String, WeakReference<ByteArrayProvider>> DEX = new WeakHashMap<>();

    /** 已按摘要核对过的工作区只读 DEX 可跨标签共享, 不额外保活工作区 */
    public static synchronized ByteArrayProvider readOnlyDex(String digest, byte[] bytes) {
        var ref = DEX.get(digest);
        var provider = ref == null ? null : ref.get();
        if (provider == null || !java.util.Arrays.equals(provider.data, bytes)) {
            provider = new ByteArrayProvider(bytes, false);
            DEX.put(digest, new WeakReference<>(provider));
        }
        return provider;
    }

    private final byte[] data;

    public ByteArrayProvider(byte[] data) {
        this(data, true);
    }

    // 工作区契约保证原始输入只读
    private ByteArrayProvider(byte[] data, boolean copy) {
        this.data = copy ? data.clone() : data;
    }

    /** 共享不可变快照, 每个解析器持有独立游标 */
    public java.nio.ByteBuffer buffer() {
        return java.nio.ByteBuffer.wrap(data).asReadOnlyBuffer();
    }

    @Override
    public int read(long address, byte[] dst, int offset, int length) {
        if (address < 0 || address >= data.length) {
            return 0;
        }
        int available = (int) Math.min(length, data.length - address);
        System.arraycopy(data, (int) address, dst, offset, available);
        return available;
    }

    @Override
    public long getSize() {
        return data.length;
    }
}
