package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.ast.expr.Expression;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/** 保存单次归约的声明作用域, 分支上下文和跨组折叠结果. */
final class ReductionState {

    // 栈顶为当前声明作用域.
    private final Deque<Set<String>> scopes = new ArrayDeque<>();
    // 嵌套处理器只使用最内层的屏蔽规则, 退出后恢复外层规则.
    private final Deque<HandlerMask> handlers = new ArrayDeque<>();
    // 当前分支的块编号, 无分支上下文时为 null.
    private Set<Integer> branchBlocks;
    // 已折叠的 PHI 表达式供后续组解析.
    private final Map<Integer, Expression> phiReplacements = new HashMap<>();
    // 已由其他语句消费, 不再单独输出的指令.
    private final Set<Integer> skippedInstructions = new HashSet<>();

    /** 仅屏蔽进入处理器时已存在的外层作用域中的指定名称. */
    private record HandlerMask(Set<String> names, Set<Set<String>> outerScopes) {}

    // 进入新的声明作用域.
    void pushScope() {
        scopes.push(new HashSet<>());
    }

    // 离开当前声明作用域.
    void popScope() {
        scopes.pop();
    }

    // 不允许局部变量遮蔽任何可见的外层同名声明.
    boolean tryDeclare(String name) {
        HandlerMask mask = handlers.peek();
        for (Set<String> scope : scopes) {
            if (!scope.contains(name)) {
                continue;
            }
            if (mask == null || !mask.names().contains(name) || !mask.outerScopes().contains(scope)) {
                return false;
            }
        }
        return !scopes.isEmpty() && scopes.peek().add(name);
    }

    // 按对象身份记录外层作用域, 避免误屏蔽内容相同的处理器局部作用域.
    void beginHandler(Set<String> names) {
        Set<Set<String>> outerScopes = Collections.newSetFromMap(new IdentityHashMap<>());
        outerScopes.addAll(scopes);
        handlers.push(new HandlerMask(names == null ? Set.of() : new HashSet<>(names), outerScopes));
        pushScope();
    }

    // 退出独立处理器作用域并恢复之前的屏蔽规则.
    void endHandler() {
        if (!scopes.isEmpty()) {
            popScope();
        }
        if (!handlers.isEmpty()) {
            handlers.pop();
        }
    }

    // 获取 PHI 解析使用的分支块集合.
    Set<Integer> branchBlocks() {
        return branchBlocks;
    }

    // 切换或恢复分支上下文.
    void setBranchBlocks(Set<Integer> blockIds) {
        branchBlocks = blockIds == null ? null : Set.copyOf(blockIds);
    }

    // 记录后续组可以直接引用的 PHI 折叠结果.
    void registerPhiReplacement(int id, Expression expression) {
        phiReplacements.put(id, expression);
    }

    // 查找指定 PHI 的替代表达式.
    Expression phiReplacement(int id) {
        return phiReplacements.get(id);
    }

    // 标记不再单独输出的指令.
    void skipInstruction(int id) {
        skippedInstructions.add(id);
    }

    // 判断指令是否已由其他语句消费.
    boolean isSkipped(int id) {
        return skippedInstructions.contains(id);
    }
}
