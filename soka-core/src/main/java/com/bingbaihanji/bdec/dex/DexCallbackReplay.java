package com.bingbaihanji.bdec.dex;

import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 直接预览依赖捕获值的匿名方法时, 从最外层创建点取得同一次发射中核准的原始方法片段. */
final class DexCallbackReplay {
    private final String owner;
    private final String key;
    // 逐级记录需要证明的外围方法, 发布时使用其已验证的地址表核对唯一分配.
    private final Map<String, Site> sites = new HashMap<>();
    private DexFrontend.Preview selected;

    private record Site(String key, String child) {}

    private DexCallbackReplay(String owner, String key) {
        this.owner = owner;
        this.key = key;
    }

    // 二进制名仅筛选候选. 普通成员方法和只读取外围 this 的回调沿用原来的独立解码路径.
    static boolean needsBindings(String owner, DexCode code) {
        if (code.accessFlags() != Modifier.PUBLIC || !numbered(owner)) {
            return false;
        }
        for (var ref : code.fieldRefs().values()) {
            if (ref.name().startsWith("val$") && (owner.equals(ref.owner()) || owner.startsWith(ref.owner() + "$"))) {
                return true;
            }
        }
        // 首层也可能只把匿名 this 交给下一层. 缺少创建点绑定时不能为它生成具名的 Outer.this.
        if (code.types().values().stream().noneMatch(t -> DexWorkspace.anonymousCandidate(t, owner))) {
            return false;
        }
        return numbered(owner.substring(0, owner.lastIndexOf('$')))
                || code.methods().values().stream().anyMatch(m -> "<init>".equals(m.name())
                && DexWorkspace.anonymousCandidate(m.owner(), owner) && m.descriptor().startsWith("(L" + owner + ";"));
    }

    private static boolean numbered(String owner) {
        int split = owner.lastIndexOf('$');
        return split > 0 && DexWorkspace.anonymousCandidate(owner, owner.substring(0, split));
    }

    // 每层都要沿真实的 EnclosingMethod 取完整原型. 外围方法发射负责核验构造参数, 字段布局和回调契约.
    static Optional<DexFrontend.Preview> preview(DexWorkspace workspace, String owner, String key) {
        var request = new DexCallbackReplay(owner, key);
        var definition = workspace.definition(owner).orElseThrow(IllegalArgumentException::new);
        for (int depth = 0; depth < DexCaptureScope.MAX_DEPTH; depth++) {
            var enclosing = definition.enclosingMethod(owner).orElseThrow(IllegalArgumentException::new);
            require(DexWorkspace.anonymousCandidate(owner, enclosing.owner()));
            definition = workspace.definition(enclosing.owner()).orElseThrow(IllegalArgumentException::new);
            String parentKey = enclosing.name() + enclosing.descriptor();
            request.sites.put(enclosing.owner(), new Site(parentKey, owner));
            owner = enclosing.owner();
            if (!numbered(owner)) {
                var parent = definition.read(owner, parentKey).orElseThrow(IllegalArgumentException::new);
                var scope = new DexWorkspace(workspace, request);
                // 外围方法后续的发布校验也必须成功, 不返回中途已渲染但所属创建点被拒绝的回调.
                var result = DexFrontend.decodeMethod(parent, owner, parentKey, scope)
                        .orElseThrow(IllegalArgumentException::new);
                request.record(owner, parentKey, parent, result);
                require(request.sites.isEmpty());
                return Optional.ofNullable(request.selected);
            }
        }
        return Optional.empty();
    }

    // 只遍历真实指令. 同一匿名类型有多个分配点时, 不能替调用者选择其中一组捕获值.
    private static void uniqueAllocation(DexCode parent, String owner, DexFrontend.Preview preview) {
        var words = parent.units();
        boolean found = false;
        for (int pc : preview.lines().keySet()) {
            if ((words[pc] & 255) == 0x22 && owner.equals(parent.types().get(Short.toUnsignedInt(words[pc + 1])))) {
                require(!found);
                found = true;
            }
        }
        require(found);
    }

    // 单对象任务在外围会被压成一行. 独立预览重新使用经核准的同一局部定义, 生成调用级行表.
    void action(DexWorkspace parent, DexCodeReader.Definition definition, DexCode.FieldRef field, String name) {
        if (!owner.equals(field.owner()) || !key.equals("run()V")) {
            return;
        }
        require(name.matches("(?:p|value)[0-9]+"));
        var code = definition.read(owner, key).orElseThrow(IllegalArgumentException::new);
        // 直线任务唯一会产生新局部量的指令是 const-string. 不能遮蔽外层对象的名称.
        var child = new DexWorkspace(parent, Map.of(field, new DexCaptureScope.Binding(name, "")));
        var preview = DexFrontend.decodeMethod(code, owner, key, child).orElseThrow(IllegalArgumentException::new);
        var words = code.units();
        for (int pc : preview.lines().keySet()) {
            require((words[pc] & 255) != 0x1a || !name.equals("value" + pc));
        }
        record(owner, key, code, preview);
    }

    // 保留回调自己的保护区和行表, 不截取或逆向换算外围方法的源码行号.
    void record(String actualOwner, String actualKey, DexCode code, DexFrontend.Preview preview) {
        var site = sites.get(actualOwner);
        if (site != null && site.key().equals(actualKey)) {
            uniqueAllocation(code, site.child(), preview);
            sites.remove(actualOwner);
        }
        if (owner.equals(actualOwner) && key.equals(actualKey)) {
            require(selected == null);
            selected = preview;
        }
    }
}
