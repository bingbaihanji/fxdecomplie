package com.bingbaihanji.soka.plugins.jadx;

import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import jadx.api.plugins.input.data.IClassData;
import jadx.api.plugins.input.data.IMethodRef;
import jadx.plugins.input.dex.DexInputPlugin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

/** 按 DEX 描述符定位类. 只软引用最近一份索引, 不持有工作区或已执行的 JADX 分析图. */
final class JadxDexIndex {
    private static final Logger log = LoggerFactory.getLogger(JadxDexIndex.class);
    private volatile SoftReference<Index> recent = new SoftReference<>(null);

    private record Index(WeakReference<DexDecompiler.Input> input, NavigableMap<String, IClassData> classes,
                         Set<String> duplicates) {
    }

    // 仅复用同一工作区同一个输入对象. 不以文件名或调用者提供的摘要复用外部输入.
    private Index index(DexDecompiler.Input input) throws IOException {
        Index cached = recent.get();
        if (cached != null && cached.input().refersTo(input)) {
            return cached;
        }
        var classes = new TreeMap<String, IClassData>();
        var duplicates = new HashSet<String>();
        try (var loader = new DexInputPlugin().loadDex(input.source().read(), input.entryName())) {
            loader.visitClasses(data -> {
                checkInterrupted();
                String type = data.getType();
                if (classes.putIfAbsent(type, data.copy()) != null) {
                    duplicates.add(type);
                }
            });
        }
        checkInterrupted();
        var result = new Index(new WeakReference<>(input), classes, duplicates);
        recent = new SoftReference<>(result);
        return result;
    }

    /** 每次交付独立的读取位置, 不能把可变的 visitor 对象交给不同请求. */
    List<IClassData> select(DexDecompiler.Input input, String target, JadxAdapterOptions options) throws IOException {
        Index index = index(input);
        String descriptor = "L" + target + ";";
        if (!index.classes().containsKey(descriptor) || index.duplicates().contains(descriptor)) {
            throw new IOException("DEX 目标类缺失或重复: " + target);
        }
        int nested = target.indexOf('$', target.lastIndexOf('/') + 2);
        String owner = "L" + (nested > 0 ? target.substring(0, nested) : target);
        var selected = new LinkedHashMap<String, IClassData>();
        Consumer<String> add = name -> {
            if (name == null) {
                return;
            }
            if (name.startsWith("[")) {
                name = name.substring(name.lastIndexOf('[') + 1);
            }
            if (!selected.containsKey(name) && !index.duplicates().contains(name)) {
                IClassData data = index.classes().get(name);
                if (data != null) {
                    selected.put(name, data.copy());
                }
            }
        };
        add.accept(descriptor);
        add.accept(owner + ";");
        String prefix = owner + "$";
        for (String type : index.classes().tailMap(prefix).keySet()) {
            if (!type.startsWith(prefix)) {
                break;
            }
            checkInterrupted();
            add.accept(type);
        }
        if (options.loadWorkspaceDependencies() && options.workspaceDependencyLimit() > 0) {
            int limit = selected.size() + options.workspaceDependencyLimit();
            int start = 0;
            for (int depth = 0; depth < options.workspaceDependencyDepth() && selected.size() < limit; depth++) {
                var layer = new ArrayList<>(selected.values());
                if (start == layer.size()) {
                    break;
                }
                for (int i = start; i < layer.size() && selected.size() < limit; i++) {
                    checkInterrupted();
                    dependencies(layer.get(i).copy(), name -> {
                        if (selected.size() < limit) {
                            add.accept(name);
                        }
                    });
                }
                start = layer.size();
            }
        }
        return new ArrayList<>(selected.values());
    }

    // 优先解析继承和签名, 再加载指令引用的类. 辅助解析失败不能阻断目标类本身.
    private static void dependencies(IClassData data, Consumer<String> add) {
        try {
            add.accept(data.getSuperType());
            data.getInterfacesTypes().forEach(add);
            data.visitFieldsAndMethods(field -> add.accept(field.getType()), method -> {
                checkInterrupted();
                IMethodRef ref = method.getMethodRef();
                ref.load();
                add.accept(ref.getReturnType());
                ref.getArgTypes().forEach(add);
                var code = method.getCodeReader();
                if (code != null) {
                    code.visitInstructions(insn -> {
                        switch (insn.getIndexType()) {
                            case TYPE_REF -> {
                                insn.decode();
                                add.accept(insn.getIndexAsType());
                            }
                            case FIELD_REF -> {
                                insn.decode();
                                add.accept(insn.getIndexAsField().getParentClassType());
                            }
                            case METHOD_REF -> {
                                insn.decode();
                                var called = insn.getIndexAsMethod();
                                called.load();
                                add.accept(called.getParentClassType());
                            }
                            default -> { }
                        }
                    });
                }
            });
        } catch (CancellationException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            checkInterrupted();
            log.debug("DEX 依赖解析不完整", ex);
        }
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("DEX 加载已取消");
        }
    }
}
