package com.bingbaihanji.bdec.dex;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 单个工作区内唯一声明的分析会话. 委托链, 父类证明和整类组装复用已核准的构造方法. */
final class DexClassAnalysis {
    // 普通方法仅顺序消费一次. 只保留可能再次被委托链请求的构造器, 不保留 SSA 或寄存器快照.
    private static final int MAX_RETAINED = 32;
    private final DexWorkspace workspace;
    private final String owner;
    final DexClassLayout layout;
    private final Set<DexClassLayout.Method> declarations = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<DexClassLayout.Method, Body> constructors = new IdentityHashMap<>();
    private DexConstructorDelegation delegation;

    // 只根据工作区唯一性索引构建, 不接收其他类或调用方临时生成的布局.
    DexClassAnalysis(DexWorkspace workspace, String owner) {
        this.workspace = workspace;
        this.owner = owner;
        layout = workspace.definition(owner).orElseThrow(IllegalArgumentException::new).layout(workspace, owner);
        declarations.addAll(layout.methods());
    }

    // 委托校验要求比普通类声明更严格, 不提前应用于无委托的类.
    DexConstructorDelegation delegation() {
        if (delegation == null) {
            delegation = new DexConstructorDelegation(this);
        }
        return delegation;
    }

    // 声明对象按身份索引, 不允许同名重载或另一份布局借用已有验证结论.
    Body body(DexClassLayout.Method method) {
        require(!Thread.currentThread().isInterrupted() && declarations.contains(method) && method.offset() != 0);
        if (!method.key().startsWith("<init>(")) {
            return new Body(method);
        }
        var known = constructors.get(method);
        if (known != null) {
            return known;
        }
        var body = new Body(method);
        if (constructors.size() < MAX_RETAINED && body.code.units().length <= 512) {
            constructors.put(method, body);
        }
        return body;
    }

    /** 正文和映射始终来自同一次发布校验, 不缓存失败或取消的结果. */
    final class Body {
        final DexCode code;
        final String key;
        private DexFrontend.Preview verified;

        // 读取方法体不触发递归发射, 委托链先完成环检查再逆序解码.
        private Body(DexClassLayout.Method method) {
            code = layout.reader().apply(method);
            key = method.key();
        }

        // 缓存命中也必须响应取消, 不复用其他工作区或匿名回调的捕获环境.
        Optional<DexFrontend.Preview> preview() {
            if (Thread.currentThread().isInterrupted()) {
                return Optional.empty();
            }
            if (verified == null) {
                verified = DexFrontend.decodeMethod(code, owner, key, workspace).orElse(null);
            }
            return Optional.ofNullable(verified);
        }
    }
}
