package com.bingbaihanji.fxdecomplie.rename;

import com.bingbaihanji.fxdecomplie.constants.RenameTypes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 重命名条目仓库:内存缓存、工作区锁、条目规范化与整表读写
 *
 * @author bingbaihanji
 * @date 2026-07-03
 */
final class RenameRepository {

    /** 沿用 RenameService 的日志分类,保持原有日志输出不变 */
    private static final Logger log = LoggerFactory.getLogger(RenameService.class);

    /** 内存缓存:workpaceHash -> 重命名条目列表,避免频繁磁盘 I/O */
    private static final ConcurrentMap<String, List<RenameEntry>> MEMORY_CACHE = new ConcurrentHashMap<>();

    /** 显示名 → 原始类名候选列表的缓存 */
    private static final ConcurrentMap<String, Map<String, List<String>>> ORIGINAL_BY_DISPLAY_CACHE =
            new ConcurrentHashMap<>();

    /** 工作区级别锁:保证同一工作区的重命名操作为串行 */
    private static final ConcurrentMap<String, Object> WORKSPACE_LOCKS = new ConcurrentHashMap<>();

    private RenameRepository() {
        throw new AssertionError("utility class");
    }

    /**
     * 释放指定工作区占用的内存缓存与锁条目
     * <p>
     * 三个静态缓存均以 workspaceHash 为键,条目生命周期应与工作区一致
     * 工作区关闭时调用本方法,避免长会话中缓存随打开过的工作区数量单调增长
     *
     * @param workspaceHash 工作区 hash (与 load/save 使用的键一致)
     */
    static void cleanupWorkspace(String workspaceHash) {
        if (workspaceHash == null) {
            return;
        }
        String safe = safe(workspaceHash);
        MEMORY_CACHE.remove(workspaceHash);
        ORIGINAL_BY_DISPLAY_CACHE.remove(workspaceHash);
        WORKSPACE_LOCKS.remove(safe);
    }

    /**
     * 批量保存重命名
     *
     * @param skipExisting 若为 true,已有 sameKey 条目保留不覆盖(用于反混淆等自动批量场景,
     *                     保护用户手动重命名不被反混淆建议覆盖)
     */
    static int saveAll(String workspaceHash, List<RenameEntry> entries, boolean skipExisting) {
        synchronized (lockFor(workspaceHash)) {
            List<RenameEntry> list = loadAll(workspaceHash);
            int applied = 0;
            for (RenameEntry entry : entries) {
                if (entry == null) {
                    continue;
                }
                RenameEntry normalized = normalizeForStorage(workspaceHash, entry);
                if (normalized.oldName().isBlank() || normalized.newName().isBlank()) {
                    continue;
                }
                if (normalized.oldName().equals(normalized.newName())) {
                    if (list.removeIf(e -> {
                        RenameEntry existing = normalize(e);
                        return sameKey(existing, normalized)
                                || sameClassRenameTarget(existing, normalized);
                    })) {
                        applied++;
                    }
                    continue;
                }
                boolean replaced = false;
                boolean skipped = false;
                for (int i = 0; i < list.size(); i++) {
                    RenameEntry e = normalize(list.get(i));
                    if (sameKey(e, normalized)) {
                        if (skipExisting) {
                            // 反混淆批量场景:已有条目可能是用户手动重命名,保留不覆盖
                            log.debug("saveAll: skipExisting=true, 保留已有条目 class={} old={} new={}",
                                    e.className(), e.oldName(), e.newName());
                            replaced = true;
                            skipped = true;
                            break;
                        }
                        // 手动重命名场景:允许覆盖
                        list.set(i, normalized);
                        replaced = true;
                        break;
                    }
                    if (sameClassRenameTarget(e, normalized)) {
                        if (skipExisting) {
                            log.debug("saveAll: skipExisting=true, 保留已有类重命名 class={} old={} new={}",
                                    e.className(), e.oldName(), e.newName());
                            replaced = true;
                            skipped = true;
                            break;
                        }
                        list.set(i, normalized);
                        replaced = true;
                        break;
                    }
                }
                if (!replaced) {
                    list.add(normalized);
                }
                if (!skipped) {
                    applied++;
                }
            }
            if (applied == 0) {
                return 0;
            }
            if (!RenameStore.write(workspaceHash, list)) {
                return 0;
            }
            MEMORY_CACHE.put(workspaceHash, List.copyOf(list));
            ORIGINAL_BY_DISPLAY_CACHE.remove(workspaceHash);
            return applied;
        }
    }

    /**
     * 加载工作区全部重命名条目
     *
     * <p>优先从内存缓存返回(避免滚动文件树时高频触发磁盘 I/O 导致卡顿),
     * 缓存未命中时才读取磁盘文件</p>
     */
    static List<RenameEntry> loadAll(String workspaceHash) {
        if (workspaceHash == null || workspaceHash.isBlank()) {
            return new ArrayList<>();
        }
        // 先查内存缓存,避免文件树滚动时 displayClassName() 触发的每条 cell 更新都走磁盘 I/O
        List<RenameEntry> cached = MEMORY_CACHE.get(workspaceHash);
        if (cached != null) {
            return new ArrayList<>(cached);
        }
        List<RenameEntry> raw = RenameStore.read(workspaceHash);
        if (raw == null) {
            return new ArrayList<>();
        }
        List<RenameEntry> result = new ArrayList<>(raw.size());
        for (RenameEntry entry : raw) {
            if (entry != null) {
                result.add(normalize(entry));
            }
        }
        result = dedupeClassRenames(result);
        MEMORY_CACHE.put(workspaceHash, List.copyOf(result));
        return result;
    }

    /** 删除重命名 */
    static void delete(String workspaceHash, RenameEntry entry) {
        synchronized (lockFor(workspaceHash)) {
            RenameEntry normalized = normalize(entry);
            List<RenameEntry> list = loadAll(workspaceHash);
            list.removeIf(e -> sameKey(normalize(e), normalized));
            if (RenameStore.write(workspaceHash, list)) {
                MEMORY_CACHE.put(workspaceHash, List.copyOf(list));
                ORIGINAL_BY_DISPLAY_CACHE.remove(workspaceHash);
            }
        }
    }

    /** 恢复最近一次保存前快照 */
    static boolean restoreLatestBackup(String workspaceHash) {
        synchronized (lockFor(workspaceHash)) {
            if (!RenameStore.restoreLatestBackup(workspaceHash)) {
                return false;
            }
            MEMORY_CACHE.remove(workspaceHash);
            ORIGINAL_BY_DISPLAY_CACHE.remove(workspaceHash);
            loadAll(workspaceHash);
            return true;
        }
    }

    /** 返回缓存的显示名 → 原始类名候选列表映射,按工作区构建并缓存 */
    static Map<String, List<String>> originalClassNameCandidatesByDisplay(String workspaceHash) {
        if (workspaceHash == null || workspaceHash.isBlank()) {
            return Map.of();
        }
        return ORIGINAL_BY_DISPLAY_CACHE.computeIfAbsent(
                workspaceHash, ws -> RenameNameResolver.buildOriginalByDisplayName(loadAll(ws)));
    }

    /** 反查显示类名对应的原始内部名,短名冲突时取第一个候选 */
    private static String originalInternalName(String className, String workspaceHash) {
        String internalName = RenameNameResolver.normalizeInternalName(className);
        if (internalName.isBlank() || workspaceHash == null || workspaceHash.isBlank()) {
            return internalName;
        }
        List<String> candidates = RenameNameResolver.originalInternalNameCandidates(
                internalName, originalClassNameCandidatesByDisplay(workspaceHash));
        if (!candidates.isEmpty()) {
            return candidates.getFirst();
        }
        return internalName;
    }

    /**
     * 规范化 RenameEntry:统一字段格式(类型小写 类名标准化为内部名 空值兜底)
     * 用于消除不同来源(用户输入 ProGuard解析 反混淆建议)的格式差异
     */
    static RenameEntry normalize(RenameEntry entry) {
        String type = safe(entry.type()).toLowerCase(Locale.ROOT);
        String className = RenameNameResolver.normalizeInternalName(entry.className());
        String oldName = safe(entry.oldName());
        String newName = safe(entry.newName());
        String desc = safe(entry.desc());
        return new RenameEntry(type, className, oldName, newName, desc);
    }

    /**
     * 为存储规范化重命名条目
     *
     * <p>对于类重命名,将 className 字段反查回原始内部名(处理多层重命名链),
     * 并更新 oldName 为原始类名的叶子名这确保持久化的条目始终以原始名为基准,
     * 不受显示名变更影响</p>
     */
    private static RenameEntry normalizeForStorage(String workspaceHash, RenameEntry entry) {
        RenameEntry normalized = normalize(entry);
        if (!RenameTypes.CLASS.equals(normalized.type()) || normalized.className().isBlank()) {
            return normalized;
        }
        // 反查原始类名:处理多层重命名链
        String originalClass = normalized.className();
        if (workspaceHash != null && !workspaceHash.isBlank()) {
            originalClass = originalInternalName(originalClass, workspaceHash);
        }
        originalClass = RenameNameResolver.normalizeInternalName(originalClass);
        String originalLeaf = RenameNameResolver.visibleClassLeaf(originalClass);
        // 如果叶子名不变,保持原条目 否则更新 oldName 为原始叶子名
        if (originalLeaf.isBlank() || originalLeaf.equals(normalized.oldName())) {
            return originalClass.equals(normalized.className()) ? normalized
                    : new RenameEntry(normalized.type(), originalClass,
                    normalized.oldName(), normalized.newName(), normalized.desc());
        }
        return new RenameEntry(normalized.type(), originalClass,
                originalLeaf, normalized.newName(), normalized.desc());
    }

    private static boolean sameKey(RenameEntry left, RenameEntry right) {
        return left.type().equals(right.type())
                && (left.className().equals(right.className())
                || RenameNameResolver.sameInternalClassName(left.className(), right.className()))
                && left.oldName().equals(right.oldName())
                && left.desc().equals(right.desc());
    }

    /**
     * 对类重命名条目去重:同一 className 只保留最后一个条目
     * 非类重命名的条目不受影响
     */
    private static List<RenameEntry> dedupeClassRenames(List<RenameEntry> entries) {
        List<RenameEntry> result = new ArrayList<>();
        for (RenameEntry entry : entries) {
            if (RenameTypes.CLASS.equals(entry.type()) && !entry.className().isBlank()) {
                result.removeIf(existing -> sameClassRenameTarget(existing, entry));
            }
            result.add(entry);
        }
        return result;
    }

    /** 判断两条类重命名条目是否指向同一目标类(className 相同) */
    private static boolean sameClassRenameTarget(RenameEntry left, RenameEntry right) {
        return RenameTypes.CLASS.equals(left.type())
                && RenameTypes.CLASS.equals(right.type())
                && !left.className().isBlank()
                && RenameNameResolver.sameInternalClassName(left.className(), right.className());
    }

    /** 获取工作区级别的锁对象,保证同一工作区的并发写操作为串行 */
    private static Object lockFor(String workspaceHash) {
        return WORKSPACE_LOCKS.computeIfAbsent(safe(workspaceHash), key -> new Object());
    }

    /** null 安全转空字符串,避免 NPE */
    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
