package com.bingbaihanji.bdec.dex;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 从已验证的创建点绑定匿名类捕获值. 方法体仍独立执行指令和成员检查. */
record DexAnonymous(List<String> declarations, String expression) {
    // 只接受直线读取后直接返回新迭代器. 发射时还须核对匿名类签名和桥接目标.
    static int iteratorResult(DexCode code, DexExceptionGraph graph, DexGenericSignature signature, String caller) {
        var words = code.units();
        int allocation = words.length - 6;
        if (!signature.result().startsWith("java.util.Iterator<") || !signature.prefix().isEmpty()
                || allocation < 0 || (words[allocation] & 255) != 0x22 || (words[allocation + 5] & 255) != 0x11) {
            return -1;
        }
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if (pc == allocation) {
                String target = code.types().get(Short.toUnsignedInt(words[pc + 1]));
                if (target == null || !DexWorkspace.anonymousCandidate(target, caller)
                        || (words[pc] & 0xff00) != (words[pc + 5] & 0xff00)) {
                    return -1;
                }
                return allocation;
            }
            int op = words[pc] & 255;
            if (op == 0x6e || op == 0x72) {
                var call = DexTypedCall.read(code, words, pc);
                if (!call.arguments().isEmpty() || !call.result().equals("Ljava/util/Iterator;")) {
                    return -1;
                }
            } else if (op != 0x54 && op != 0x0c && op != 7) {
                return -1;
            }
        }
        return -1;
    }

    // 只捕获寄存器当前的稳定值, 不在回调中重复计算调用或重新读取外围字段.
    static DexAnonymous render(DexWorkspace workspace, String caller, String key, DexTypedCall call,
                               List<String> args, int pc, String inferred, DexTypedRegisters slots) {
        String owner = call.method().owner();
        var def = workspace.definition(owner).orElseThrow(IllegalArgumentException::new);
        var enclosing = def.enclosingMethod(owner).orElseThrow(IllegalArgumentException::new);
        require(enclosing.owner().equals(caller) && key.equals(enclosing.name() + enclosing.descriptor()));
        var node = workspace.node(owner).orElseThrow(IllegalArgumentException::new);
        String descriptor = call.method().descriptor();
        var init = def.read(owner, "<init>" + descriptor).orElseThrow(IllegalArgumentException::new);
        require(init.accessFlags() == DexMemberFlags.ACC_CONSTRUCTOR && init.exceptions().isEmpty()
                && (init.signature().isEmpty() || init.signature().equals("()V")));
        String contract = workspace.allocationType(owner, caller);
        boolean stateful = contract.equals("Ljava/util/Iterator;") && !init.fields().isEmpty();
        var fields = stateful ? DexCaptureLayout.iteratorFields(init, node, owner, caller)
                : DexCaptureLayout.fields(init, node, descriptor);
        require(!fields.isEmpty() && fields.size() == args.size());
        var declarations = new ArrayList<String>();
        var bindings = new HashMap<DexCode.FieldRef, DexCaptureScope.Binding>();
        for (int i = 0; i < args.size(); i++) {
            String type = call.arguments().get(i).type();
            String field = fields.get(i);
            String value = args.get(i);
            String name;
            String generic = "";
            if (field.startsWith("this$")) {
                require(i == 0 && value.equals("this") && type.equals("L" + caller + ";"));
                // 嵌套匿名类没有可写出的 Outer.this 名称, 仅允许继续读取上层捕获.
                name = workspace.inCallback() ? "" : workspace.type(type, caller) + ".this";
            } else {
                if (workspace.inCallback()) {
                    require(workspace.capturedLocal(value, type));
                    var binding = new DexCaptureScope.Binding(value, slots.generic(call.arguments().get(i).slot()));
                    bindings.put(new DexCode.FieldRef(owner, field, type), binding);
                    continue;
                }
                require(value.matches("(?:p|value)[0-9]+"));
                name = "capture" + pc + "_" + i;
                String source = workspace.type(type, caller);
                if (type.equals("Ljava/util/Iterator;")) {
                    String declared = slots.generic(call.arguments().get(i).slot());
                    if (declared.startsWith("java.util.Iterator<")) {
                        generic = declared;
                        source = declared;
                    }
                }
                declarations.add("final " + source + " " + name + " = " + value);
            }
            bindings.put(new DexCode.FieldRef(owner, field, type), new DexCaptureScope.Binding(name, generic));
        }
        // 同一匿名对象的初始化块与回调共享捕获值, 不共享解析额度或外围字段缓存.
        var captures = Map.copyOf(bindings);
        String signature = def.reader().classSignature(def.entry());
        var bodies = new StringBuilder();
        String sourceType;
        if (contract.equals("Ljava/util/Iterator;")) {
            var targets = node.methods().stream().filter(m -> m.name().equals("next")
                    && m.accessFlags() == Modifier.PUBLIC && m.descriptor().startsWith("()L")).toList();
            require(targets.size() == 1);
            String target = targets.getFirst().descriptor();
            String element = target.substring(2);
            require(signature.equals("Ljava/lang/Object;Ljava/util/Iterator<" + element + ">;"));
            sourceType = "java.util.Iterator<" + workspace.type(element, caller) + ">";
            require(sourceType.equals(inferred));
            var bridge = def.read(owner, "next()Ljava/lang/Object;").orElseThrow(IllegalArgumentException::new);
            DexCaptureLayout.verifyBridge(bridge, owner, target);
            if (stateful) {
                bodies.append(DexAnonymousState.render(owner, init, node, new DexWorkspace(workspace, captures)));
            }
            bodies.append(body(new DexWorkspace(workspace, captures), def, owner, "hasNext()Z"));
            bodies.append(body(new DexWorkspace(workspace, captures), def, owner, "next" + target));
        } else {
            require(signature.isEmpty() && inferred == null);
            sourceType = workspace.type(contract, caller);
            var method = node.methods().stream().filter(m -> m.accessFlags() == Modifier.PUBLIC)
                    .findFirst().orElseThrow(IllegalArgumentException::new);
            if (contract.equals("Ljava/lang/Runnable;")) {
                require(method.name().equals("run") && method.descriptor().equals("()V"));
            }
            bodies.append(body(new DexWorkspace(workspace, captures), def, owner, method.name() + method.descriptor()));
        }
        return new DexAnonymous(List.copyOf(declarations), "new " + sourceType + "() {\n" + bodies + "    }");
    }

    // 回调有自己的地址空间. 外层行表只映射创建指令和实际后续语句.
    private static String body(DexWorkspace child, DexCodeReader.Definition def, String owner, String key) {
        var code = def.read(owner, key).orElseThrow(IllegalArgumentException::new);
        require(code.accessFlags() == Modifier.PUBLIC && code.exceptions().isEmpty() && code.signature().isEmpty());
        var preview = DexFrontend.decodeMethod(code, owner, key, child).orElseThrow(IllegalArgumentException::new);
        child.recordCallback(owner, key, code, preview);
        return preview.source().indent(8);
    }
}
