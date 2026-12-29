package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** 原样转发类形参的继承边. 不把部分绑定或重排后的实参降级为裸类型. */
record DexClassProjection(List<String> variables, String source) {
    // 每条父接口边独立核对签名和声明, 不允许跨接口的擦除冲突.
    static DexClassProjection interfaces(String owner, DexWorkspace workspace, DexClassLayout layout) {
        if (DexIterableContract.matches(layout)) {
            return DexIterableContract.project(owner, workspace, layout);
        }
        require(Modifier.isInterface(layout.flags()) && layout.methods().isEmpty());
        String signature = layout.header().signature();
        int split = signature.indexOf('>') + 1;
        require(split > 0 && signature.length() <= 8192);
        String prefix = signature.substring(0, split) + "Ljava/lang/Object;";
        var names = DexGenericSignature.classVariables(prefix);
        var sources = new ArrayList<String>();
        var seen = new HashSet<String>();
        var methods = new HashSet<String>();
        int offset = prefix.length();
        require(signature.startsWith(prefix));
        for (String contract : layout.contracts()) {
            require(!owner.equals(contract) && seen.add(contract));
            workspace.verifyPackageRoot(contract, owner);
            var base = workspace.analysis(contract).layout;
            require(Modifier.isInterface(base.flags()) && base.contracts().isEmpty() && base.header().member() == null
                    && DexHierarchy.visibleType(contract, owner, base.flags()));
            var params = DexGenericSignature.classVariables(base.header().signature());
            require(params.size() == names.size());
            // 按原始类型描述符逐边消费, 即便两个接口元数相同也不能交换顺序.
            String edge = "L" + contract + "<T" + String.join(";T", names) + ";>;";
            require(signature.startsWith(edge, offset));
            offset += edge.length();
            for (var method : base.methods()) {
                require(method.offset() == 0 && methods.add(DexClassLayout.Method.inheritedKey(method.key())));
                DexClassHeader.abstractMethod(contract, workspace, method, DexClassVariables.unbounded(params));
            }
            sources.add(DexTypes.sourceName(contract) + "<" + String.join(", ", names) + ">");
        }
        require(offset == signature.length());
        return new DexClassProjection(names, String.join(", ", sources));
    }

    // 只允许同名同序的无界变量, 此时父方法与子方法的原始签名可以直接比较.
    static DexClassProjection superclass(String owner, DexWorkspace workspace, DexClassLayout layout) {
        require(layout.contracts().isEmpty());
        String parent = layout.parent();
        var names = DexGenericSignature.classVariables(workspace.classSignature(parent));
        var edge = DexGenericSignature.parent(layout.header().signature(), parent,
                name -> name.equals(parent) ? names.size() : -1, name -> workspace.verifySignatureType(name, owner));
        require(names.equals(edge.variables()) && !names.isEmpty());
        require(edge.source().equals(DexTypes.sourceName(parent) + "<" + String.join(", ", names) + ">"));
        return new DexClassProjection(names, edge.source());
    }
}
