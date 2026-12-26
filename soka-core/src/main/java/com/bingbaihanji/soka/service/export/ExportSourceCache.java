package com.bingbaihanji.soka.service.export;

import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;

import java.util.Map;

/**
 * 导出只读源码缓存 — 命中时跳过反编译；导出流程不回写.
 *
 * @author bingbaihanji
 * @date 2026-10-29
 */
@FunctionalInterface
public interface ExportSourceCache {

    /** 未声明原生 DEX 缓存能力的旧实现直接未命中, 不能把 DEX 当作 class 查询. */
    default String loadDex(FileTreeNode node, DexDecompiler.Input dex,
                           DecompilerTypeEnum engine, Map<String, String> options) {
        return null;
    }

    /** 空实现：永不命中 */
    static ExportSourceCache none() {
        return (node, classBytes, engine, options) -> null;
    }

    /**
     * 查询类源码.
     *
     * @param node       类文件节点
     * @param classBytes 类字节码
     * @param engine     导出引擎
     * @param options    引擎选项
     * @return 原始反编译源码；未命中返回 null
     */
    String load(FileTreeNode node, byte[] classBytes,
                DecompilerTypeEnum engine, Map<String, String> options);
}
