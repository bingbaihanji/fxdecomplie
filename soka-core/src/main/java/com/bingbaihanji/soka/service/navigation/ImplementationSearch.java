package com.bingbaihanji.soka.service.navigation;

import com.bingbaihanji.soka.bytecode.ClassFileMetadata;
import com.bingbaihanji.soka.bytecode.ClassFileParser;
import com.bingbaihanji.soka.model.workspace.ClassIndexEntry;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver.Symbol;
import com.bingbaihanji.soka.service.search.UsageSearchService;
import org.objectweb.asm.Opcodes;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CancellationException;

/** UI 与 MCP 共享的工作区实现查询. 只返回声明点, 不为未覆写方法的子类制造重复结果. */
public final class ImplementationSearch {
    private static final int NON_VIRTUAL = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC;

    private ImplementationSearch() {
        throw new AssertionError("utility class");
    }

    /** 类查询返回传递子类型, 方法查询返回相同 JVM 签名的非抽象实例方法. */
    public static List<Symbol> find(WorkspaceIndex index, Symbol target) {
        boolean method = !target.name().isEmpty();
        boolean packageOnly = false;
        if (method) {
            if (!target.descriptor().startsWith("(") || target.name().startsWith("<")) {
                return List.of();
            }
            var original = method(index.findClass(target.owner()), target);
            if (original == null || (original.accessFlags() & (NON_VIRTUAL | Opcodes.ACC_FINAL)) != 0) {
                return List.of();
            }
            packageOnly = (original.accessFlags() & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) == 0;
        }
        var children = index.subclassesByParent();
        var queue = new ArrayDeque<String>();
        var visited = new HashSet<String>();
        var result = new ArrayList<Symbol>();
        visited.add(target.owner());
        queue.add(target.owner());
        while (!queue.isEmpty()) {
            if (Thread.currentThread().isInterrupted()) {
                throw new CancellationException("实现查询已取消");
            }
            for (String child : children.getOrDefault(queue.removeFirst(), List.of())) {
                if (!visited.add(child)) {
                    continue;
                }
                queue.addLast(child);
                if (method) {
                    if (packageOnly && !packageOf(child).equals(packageOf(target.owner()))) {
                        continue;
                    }
                    var entry = index.findClass(child);
                    var match = method(entry, target);
                    if (match == null || (match.accessFlags() & (NON_VIRTUAL | Opcodes.ACC_ABSTRACT)) != 0) {
                        continue;
                    }
                    if ((match.accessFlags() & Opcodes.ACC_BRIDGE) != 0) {
                        // 泛型擦除和协变返回值会生成桥接方法. 反编译器通常隐藏桥接声明.
                        var bridge = new Symbol(child, target.name(), target.descriptor());
                        var delegates = bridgeTargets(entry, bridge);
                        if (!delegates.isEmpty()) {
                            result.addAll(delegates);
                            continue;
                        }
                    }
                }
                result.add(new Symbol(child, target.name(), target.descriptor()));
            }
        }
        result.sort(Comparator.comparing(Symbol::owner));
        return List.copyOf(result);
    }

    // 只跟随字节码中实际存在的同类同名转发, 不按参数数量猜测泛型实现.
    private static List<Symbol> bridgeTargets(ClassIndexEntry entry, Symbol bridge) {
        byte[] bytes = entry.readBytes();
        if (bytes == null) {
            return List.of();
        }
        return UsageSearchService.calls(bytes, bridge).stream()
                .map(UsageSearchService.CallSite::callee)
                .filter(s -> s.owner().equals(bridge.owner()) && s.name().equals(bridge.name()) && !s.equals(bridge))
                .distinct().filter(s -> {
                    var delegate = method(entry, s);
                    return delegate != null && (delegate.accessFlags()
                            & (NON_VIRTUAL | Opcodes.ACC_ABSTRACT | Opcodes.ACC_BRIDGE)) == 0;
                }).toList();
    }

    /** 先按索引排除无关类, 仅对签名命中的候选读取访问标志. */
    private static ClassFileMetadata.MemberInfo method(ClassIndexEntry entry, Symbol target) {
        if (entry == null || entry.methods().stream().noneMatch(m -> target.name().equals(m.name())
                && target.descriptor().equals(m.descriptor()))) {
            return null;
        }
        var methods = entry.dexInfo() != null ? entry.dexInfo().methodSignatures().stream()
                : ClassFileParser.tryParse(entry.readBytes()).stream().flatMap(c -> c.methods().stream());
        return methods
                .filter(m -> target.name().equals(m.name()) && target.descriptor().equals(m.descriptor()))
                .findFirst().orElse(null);
    }

    private static String packageOf(String owner) {
        return owner.substring(0, Math.max(0, owner.lastIndexOf('/')));
    }
}
