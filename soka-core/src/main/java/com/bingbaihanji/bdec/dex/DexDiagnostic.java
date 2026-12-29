package com.bingbaihanji.bdec.dex;

import java.util.Objects;
import java.util.Optional;

/** 一次原生方法预览的结果. 原因表示未通过的校验阶段, 不推测输入损坏或缺少依赖的具体来源. */
public record DexDiagnostic(Optional<DexFrontend.Preview> preview, Reason reason) {
    /** 无法证明唯一声明和无法读取方法体分别统计, 不把它们当作不支持的操作码. */
    public enum Reason {
        ACCEPTED, CANCELLED, INVALID_INPUT, CLASS_UNAVAILABLE, METHOD_UNAVAILABLE, METHOD_FLAGS,
        METHOD_NAME, NO_CODE, SUPER_CONSTRUCTOR, NESTED_CONSTRUCTOR, SIZE_LIMIT, SIGNATURE,
        INTEGER_FLOW, INSTRUCTION_GRAPH, INVOKE_REFERENCE, FIELD_REFERENCE, REGISTER_TYPES, GENERIC_FLOW,
        EXCEPTION_FLOW, LOOP, BRANCH, CONSTRUCTOR, STRAIGHT_LINE, EXTERNAL_MEMBER, PUBLICATION,
        // 无独立源码声明的入口单独计数, 不将它们计入已发布的普通方法.
        ANONYMOUS_CONSTRUCTOR, SYNTHETIC,
        // 区分确定赋值未通过和普通指令发射失败, 单列前向合流的最后一次结构化尝试.
        FINAL_ASSIGNMENT, FORWARD_REGION,
        // 单独请求匿名回调时, 无法证明创建点或完整外围绑定.
        CAPTURE_SCOPE
    }

    public DexDiagnostic {
        Objects.requireNonNull(reason);
        if (preview.isPresent() != (reason == Reason.ACCEPTED)) {
            throw new IllegalArgumentException("预览内容与诊断状态不一致");
        }
    }

    // 每次方法调用独占进度, 不把上次失败或回退路径的状态带到下一个方法.
    static final class Progress {
        Reason stage = Reason.INVALID_INPUT;

        DexDiagnostic finish(Optional<DexFrontend.Preview> result) {
            if (Thread.currentThread().isInterrupted()) {
                return new DexDiagnostic(Optional.empty(), Reason.CANCELLED);
            }
            return new DexDiagnostic(result, result.isPresent() ? Reason.ACCEPTED : stage);
        }
    }
}
