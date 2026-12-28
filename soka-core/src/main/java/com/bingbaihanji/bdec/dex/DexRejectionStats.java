package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexDiagnostic.Reason;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 单次请求内汇总 DEX 方法诊断, 不保留输入数据或预览对象. 不支持并发写入. */
public final class DexRejectionStats {
    // 每种失败原因独立限制样例数量.
    private static final int SAMPLE_LIMIT = 3;
    // 仅记录出现过的失败原因.
    private final EnumMap<Reason, Integer> counts = new EnumMap<>(Reason.class);
    // 按请求内的处理顺序保留方法标识.
    private final EnumMap<Reason, List<String>> samples = new EnumMap<>(Reason.class);
    // 成功结果不占用失败样例配额.
    private int accepted;

    /** 累加一次诊断. 缺少类名或方法键的失败仍计数, 但不生成样例. */
    public void add(String owner, String key, DexDiagnostic result) {
        Reason reason = Objects.requireNonNull(result, "result").reason();
        if (reason == Reason.ACCEPTED) {
            accepted++;
            return;
        }
        counts.merge(reason, 1, Integer::sum);
        if (owner == null || key == null || owner.length() > 512 || key.length() > 4096) {
            return;
        }
        var examples = samples.computeIfAbsent(reason, _ -> new ArrayList<>(SAMPLE_LIMIT));
        if (examples.size() < SAMPLE_LIMIT) {
            examples.add(owner + "#" + key);
        }
    }

    /** 返回各失败原因的计数快照. */
    public Map<Reason, Integer> counts() {
        return Map.copyOf(counts);
    }

    /** 返回成功生成预览的方法数. */
    public int accepted() {
        return accepted;
    }

    /** 返回各失败原因的前三个 owner#key 样例, 映射和列表均为不可变快照. */
    public Map<Reason, List<String>> samples() {
        var snapshot = new EnumMap<Reason, List<String>>(Reason.class);
        samples.forEach((reason, examples) -> snapshot.put(reason, List.copyOf(examples)));
        return Map.copyOf(snapshot);
    }
}
