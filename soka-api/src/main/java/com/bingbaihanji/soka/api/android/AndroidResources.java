package com.bingbaihanji.soka.api.android;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/** 资源查询契约, 不暴露解析库及宿主工作区类型. */
public interface AndroidResources {
    /** 同一标识下的所有配置, 不合并不同语言或密度. */
    record Entry(int id, String packageName, String type, String name, List<Variant> variants) {
        /** 保留资源表顺序并防止调用方修改. */
        public Entry {
            variants = List.copyOf(variants);
        }

        /** 返回无符号的八位资源编号. */
        public String hex() {
            return "0x%08x".formatted(id);
        }

        /** 返回不含包名的资源名称. */
        public String key() {
            return type + "/" + name;
        }
    }

    /** 配置值, 引用和父样式为零时表示不存在, 文件路径与普通文本分开存放. */
    record Variant(String config, String locale, String value, String path, int reference, boolean themeAttribute,
                   int parent, List<Item> items) {
        /** 保留复合值顺序. */
        public Variant {
            items = List.copyOf(items);
        }
    }

    /** 样式, 数组及复数中的一个值. */
    record Item(int keyId, String key, String value, int reference) { }

    /** 引用位置. 源文件行从 1 开始, 指令序号从 0 开始, 不适用时分别为 0 和 -1. */
    record Usage(int id, String path, String method, int instruction, int line, String kind, boolean candidate) { }

    /** 工作区持有的只读资源快照. */
    interface Table {
        /** 列出所有资源. */
        List<Entry> entries();

        /** 按编号解析. */
        Optional<Entry> find(int id);

        /** 按完整名称, Java 字段, XML 引用或数字解析, 多义时拒绝选择. */
        Optional<Entry> resolve(String token);

        /** 按文件路径查找表中声明的资源类型, 不推测混淆前目录. */
        boolean hasFileType(String path, String type);

        /** 解码二进制或明文 XML. */
        String xml(byte[] bytes) throws IOException;
    }
}
