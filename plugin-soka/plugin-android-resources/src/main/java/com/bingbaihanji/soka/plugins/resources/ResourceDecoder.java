package com.bingbaihanji.soka.plugins.resources;

import com.bingbaihanji.soka.service.android.AndroidResourceProvider;
import com.bingbaihanji.sunsen.api.annotation.Extension;
import com.reandroid.apk.AndroidFrameworks;
import com.reandroid.arsc.chunk.TableBlock;
import com.reandroid.arsc.model.ResourceEntry;
import com.reandroid.arsc.value.ResConfig;
import com.reandroid.arsc.value.ResValueMap;
import com.reandroid.arsc.value.ValueItem;
import com.reandroid.arsc.value.ValueType;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 将二进制资源表转换为与解析库无关的工作区快照. */
@Extension(id = "soka.android.resources.arsc", description = "安卓二进制资源表")
public final class ResourceDecoder implements AndroidResourceProvider {
    // 只允许真实的文件资源类型, 不把字符串内容当作文件名.
    private static final Set<String> FILE_TYPES = Set.of("anim", "animator", "drawable", "font", "interpolator",
            "layout", "menu", "mipmap", "navigation", "raw", "transition", "xml", "color");

    /** 使用内置平台符号解码系统属性, 不将平台包混入应用索引. */
    @Override
    public Session open(byte[] arsc) throws IOException {
        try {
            TableBlock block = new TableBlock();
            if (arsc.length > 0) {
                ChunkBounds.check(arsc, 2);
                block.readBytes(new ByteArrayInputStream(arsc));
            }
            block.addFramework(AndroidFrameworks.getLatest().getTableBlock());
            List<Entry> entries = new ArrayList<>();
            var resources = block.getResources();
            while (resources.hasNext()) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("资源解析已中断");
                }
                ResourceEntry resource = resources.next();
                var variants = new ArrayList<Variant>();
                var configs = resource.iterator(true);
                while (configs.hasNext()) {
                    variants.add(variant(configs.next()));
                }
                if (!variants.isEmpty() && resource.getName() != null && resource.getType() != null) {
                    entries.add(new Entry(resource.getResourceId(), Objects.toString(resource.getPackageName(), ""),
                            resource.getType(), resource.getName(), variants));
                }
            }
            return new ResourceTable(block, entries);
        } catch (RuntimeException | StackOverflowError e) {
            throw new IOException("无法解析 resources.arsc", e);
        }
    }

    // 配置限定符用于区分同一语言的密度, 横竖屏和版本变体.
    private static Variant variant(com.reandroid.arsc.value.Entry entry) {
        ResConfig config = entry.getResConfig();
        String qualifiers = config.getQualifiers().replaceFirst("^-", "");
        String locale = Stream.of(config.getLanguage(), config.getLocaleScript(), config.getRegion(),
                        config.getLocaleVariant()).filter(Objects::nonNull).filter(s -> !s.isBlank())
                .collect(Collectors.joining("-"));
        String tag = locale.isEmpty() ? "default" : locale;
        String key = qualifiers.isEmpty() ? "default" : qualifiers;
        var map = entry.getResTableMapEntry();
        if (map != null) {
            List<Item> items = new ArrayList<>();
            for (ResValueMap item : map.listResValueMap()) {
                String name = Objects.toString(item.decodeName(true),
                        Objects.toString(item.getAttributeType(), "0x%08x".formatted(item.getNameId())));
                items.add(new Item(item.getNameId(), name, value(item), reference(item)));
            }
            return new Variant(key, tag, "", "", 0, false, map.getParentId(), items);
        }
        var raw = entry.getResValue();
        String text = value(raw);
        String path = raw.getValueType() == ValueType.STRING && FILE_TYPES.contains(entry.getTypeName())
                && !text.startsWith("/") && !text.contains("..") && !text.contains("\\") ? text : "";
        return new Variant(key, tag, text, path, reference(raw),
                raw.getValueType() == ValueType.ATTRIBUTE, 0, List.of());
    }

    // 未知类型保留原始值而不是丢弃条目.
    private static String value(ValueItem item) {
        String text = item.decodeValue();
        return text != null ? text : "0x%08x".formatted(item.getData());
    }

    // 动态库编号没有运行时包映射, 不绑定到同号本地资源.
    private static int reference(ValueItem item) {
        var type = item.getValueType();
        return type == ValueType.REFERENCE || type == ValueType.ATTRIBUTE ? item.getData() : 0;
    }
}
