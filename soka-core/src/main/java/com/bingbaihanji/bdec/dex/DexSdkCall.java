package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.Optional;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 核实内联调用的真实 SDK 声明. 本地接收者可以继承平台方法, 但不能用同名覆盖替代它. */
final class DexSdkCall {
    // 只提供无状态的声明核验.
    private DexSdkCall() {
        throw new AssertionError();
    }

    // 从符号接收者开始解析, 在最终声明处核对泛型和异常, 不先跳过本地父链.
    static void verify(DexWorkspace workspace, String caller, DexCode.Method target, boolean stat) {
        String owner = target.owner();
        var library = workspace.libraries();
        var hierarchy = new DexHierarchy(name -> declaration(workspace, name));
        var type = declaration(workspace, owner).orElseThrow(IllegalArgumentException::new);
        require(Modifier.isPublic(type.flags()) && !Modifier.isInterface(type.flags()) && !owner.contains("$"));
        var resolved = hierarchy.method(owner, target.name(), target.descriptor(), caller, stat)
                .orElseThrow(IllegalArgumentException::new);
        String declaring = resolved.owner();
        String key = target.name() + target.descriptor();
        require(declaring.startsWith("android/") && !declaring.contains("$")
                && !library.genericMethod(declaring, key) && library.exceptions(declaring, key).isEmpty()
                && Modifier.isPublic(resolved.accessFlags())
                && (resolved.accessFlags() & (AccessFlags.ACC_BRIDGE | AccessFlags.ACC_SYNTHETIC)) == 0);
        var sdk = library.node(declaring).orElseThrow(IllegalArgumentException::new);
        require(Modifier.isPublic(sdk.flags()) && !Modifier.isInterface(sdk.flags()));
        if (stat || library.contains(owner)) {
            require(owner.equals(declaring));
        }
        if (!library.plainType(declaring)) {
            require(stat);
            verifySelfInterfaces(library, declaring, sdk);
        }
        if (stat) {
            verifyQualifier(workspace, hierarchy, caller, owner);
        }
    }

    // 调用方及各层外围的同名字段都可能遮蔽静态限定名. 只沿实际外围注解回溯.
    private static void verifyQualifier(DexWorkspace workspace, DexHierarchy hierarchy, String scope,
                                        String owner) {
        String root = owner.substring(0, owner.indexOf('/'));
        for (int depth = 0; depth <= DexCaptureScope.MAX_DEPTH; depth++) {
            workspace.verifyPackageRoot(owner, scope);
            require(hierarchy.unshadowed(scope, root));
            if (!scope.contains("$")) {
                return;
            }
            var definition = workspace.definition(scope).orElseThrow(IllegalArgumentException::new);
            scope = definition.enclosingOwner(scope).orElseThrow(IllegalArgumentException::new);
        }
        throw new IllegalArgumentException();
    }

    // 直接声明的非泛型静态方法不依赖接收者替换. 只接受与实际父边逐项相符的 Interface<Self>.
    private static void verifySelfInterfaces(DexClassPath library, String owner, DexHierarchy.Node sdk) {
        var expected = new StringBuilder("L").append(sdk.parent()).append(';');
        boolean parameterized = false;
        for (String contract : sdk.interfaces()) {
            expected.append('L').append(contract);
            String signature = library.classSignature(contract);
            if (!signature.isEmpty()) {
                require(DexGenericSignature.classVariables(signature).size() == 1);
                expected.append("<L").append(owner).append(";>");
                parameterized = true;
            }
            expected.append(';');
        }
        require(parameterized && library.classSignature(owner).contentEquals(expected));
    }

    // 不允许同名遮蔽, 隐式 Object 或用本地类补全 SDK 内部的继承边.
    private static Optional<DexHierarchy.Node> declaration(DexWorkspace workspace, String name) {
        var library = workspace.libraries();
        boolean local = workspace.definition(name).isPresent();
        require(!local || !library.contains(name));
        var result = local ? workspace.node(name) : library.node(name);
        var node = result.orElseThrow(IllegalArgumentException::new);
        require(name.equals("java/lang/Object") == (node.parent() == null));
        if (!local) {
            require((node.parent() == null || library.contains(node.parent()))
                    && node.interfaces().stream().allMatch(library::contains));
        }
        return result;
    }
}
