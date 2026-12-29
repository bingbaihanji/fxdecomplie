package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 静态成员的源码绑定. 同时验证实际声明、符号所有者和限定名各段的遮蔽关系. */
final class DexStaticQualifier {
    private final DexTypeVisibility visibility;
    // 不使用普通赋值的占位父边. DexHierarchy 只持有查找入口, 每次解析独立建图.
    private final DexHierarchy declarations = new DexHierarchy(this::staticNode);

    // 仅在当前工作区复用已核准的本地静态块写入, 不缓存方法体.
    private final Map<String, Set<DexCode.FieldRef>> initialized = new HashMap<>();

    // 限定名核验不使用缺失声明的推测父边.
    DexStaticQualifier(DexTypeVisibility visibility) {
        this.visibility = visibility;
    }

    // 合成静态访问器在调用者内展开, 还须同时排除外围作用域对限定名首段的遮蔽.
    void verifyAccessor(String outer, String caller, String qualifier) {
        verifyQualifierRoot(outer, caller, qualifier);
        verifyQualifierScopes(outer, outer, qualifier);
    }

    // 静态访问需要完整的声明表, 不能把平台父边占位当作没有同名字段的证明.
    private Optional<DexHierarchy.Node> staticNode(String owner) {
        boolean local = visibility.definition(owner).isPresent();
        require(!local || !visibility.libraries.contains(owner));
        var declaration = local ? visibility.node(owner) : visibility.libraries.node(owner);
        declaration.ifPresent(type -> {
            int flags = type.flags();
            require((flags & ~(Modifier.PUBLIC | Modifier.FINAL | Modifier.ABSTRACT | Modifier.INTERFACE
                    | AccessFlags.ACC_SUPER | AccessFlags.ACC_ENUM | AccessFlags.ACC_ANNOTATION)) == 0);
            require(!Modifier.isInterface(flags) || Modifier.isAbstract(flags));
            require(!Modifier.isFinal(flags) || !Modifier.isAbstract(flags));
            require("java/lang/Object".equals(owner) == (type.parent() == null));
        });
        return declaration;
    }

    // 核准符号所有者本身, 不能改用实际声明类绕过隐藏或把二进制名猜成成员限定名.
    void verifyStaticQualifier(String owner, String caller) {
        require(owner.contains("/") || !caller.contains("/"));
        if (owner.contains("$") && visibility.definition(owner).isPresent()) {
            var member = visibility.definition(owner).flatMap(d -> d.memberClass(owner))
                    .orElseThrow(IllegalArgumentException::new);
            require(Modifier.isStatic(member.accessFlags()));
            verifyMemberQualifier(owner, caller, member);
            return;
        }
        String source = owner.contains("$")
                ? visibility.libraries.sourceName(owner, declarations::unshadowed).orElseThrow(IllegalArgumentException::new)
                : DexTypes.sourceName(owner);
        verifyQualifierRoot(owner, caller, source);
    }

    // 已验证的本地嵌套类也必须检查限定名首段, 防止静态调用绑定到同名字段.
    private void verifyQualifierRoot(String owner, String caller, String source) {
        String root = source.split("\\.", 2)[0];
        require(!root.matches("(?:p|value)[0-9]+") && declarations.unshadowed(caller, root));
        visibility.verifyPackageRoot(owner, caller);
    }

    // 发射时可能为读取结果声明局部变量, 数组也必须核准引用元素类型.
    private void verifyStaticValueType(String descriptor, String caller) {
        int start = descriptor.lastIndexOf('[') + 1;
        if (descriptor.charAt(start) != 'L') {
            return;
        }
        String owner = descriptor.substring(start + 1, descriptor.length() - 1);
        require(owner.contains("/") || !caller.contains("/"));
        var type = staticNode(owner);
        require(type.isPresent() ? DexHierarchy.visibleType(owner, caller, type.get().flags())
                : DexGenericSignature.publicPlatformType(owner));
        if (owner.contains("$") && visibility.definition(owner).isPresent()) {
            // 普通成员值须有公开静态声明, 限定名各段沿用静态访问的遮蔽检查.
            if ((type.orElseThrow(IllegalArgumentException::new).flags() & AccessFlags.ACC_ENUM) == 0) {
                var member = visibility.definition(owner).flatMap(d -> d.memberClass(owner))
                        .orElseThrow(IllegalArgumentException::new);
                require(Modifier.isPublic(member.accessFlags()) && Modifier.isStatic(member.accessFlags()));
                verifyMemberQualifier(owner, caller, member);
                return;
            }
            visibility.type(descriptor, caller);
        } else {
            require(!owner.contains("$") || visibility.libraries.sourceName(owner).isPresent());
        }
    }

    // 静态读写共用声明核准. 保留 final 供写入检查, 不能让 javac 把外部读取改成常量加载.
    DexCode.Field staticField(DexCode.FieldRef ref, String caller) {
        require(ref != null && DexTypes.validOwner(ref.owner()) && DexTypes.validOwner(caller));
        var member = declarations.field(ref.owner(), ref.name(), ref.descriptor(), caller, true)
                .orElseThrow(IllegalArgumentException::new);
        verifyStaticQualifier(ref.owner(), caller);
        String descriptor = member.descriptor();
        int flags = member.flags();
        int declaring = staticNode(member.owner()).orElseThrow(IllegalArgumentException::new).flags();
        // SDK 不经过 DEX 的字段分组校验, 必须排除方法标记和非法的接口字段.
        if ((flags & AccessFlags.ACC_ENUM) != 0) {
            require((declaring & AccessFlags.ACC_ENUM) != 0 && descriptor.equals("L" + member.owner() + ";")
                    && flags == (Modifier.PUBLIC | Modifier.STATIC | Modifier.FINAL | AccessFlags.ACC_ENUM));
        } else {
            require((flags & ~Modifier.fieldModifiers()) == 0);
            require(!Modifier.isInterface(declaring) || flags == (Modifier.PUBLIC | Modifier.STATIC | Modifier.FINAL));
        }
        verifyStaticValueType(descriptor, caller);
        boolean isFinal = Modifier.isFinal(flags);
        if (isFinal && !member.owner().equals(caller) && !member.runtimeValue()
                && (descriptor.length() == 1 || descriptor.equals("Ljava/lang/String;"))) {
            // 只补充直接声明的本地基本类型字段. 未知平台声明和字符串仍须有原有的常量属性证据.
            require(descriptor.length() == 1 && member.owner().equals(ref.owner()) && !ref.owner().contains("$"));
            verifyQualifierScopes(ref.owner(), caller, DexTypes.sourceName(ref.owner()));
            require(initialized.computeIfAbsent(ref.owner(), owner -> DexFieldInitializers.read(owner,
                    visibility.definition(owner).orElseThrow(IllegalArgumentException::new))).contains(ref));
        }
        return new DexCode.Field(member.name(), descriptor, isFinal, true, false, "", Modifier.isVolatile(flags));
    }

    // 具名静态成员类需要同时证明源码名称, 限定名首段和实际方法声明.
    void verifyStaticMember(DexCode.Method method, String caller) {
        String owner = method.owner();
        var def = visibility.definition(owner).orElseThrow(IllegalArgumentException::new);
        var member = def.memberClass(owner).orElseThrow(IllegalArgumentException::new);
        require(Modifier.isStatic(member.accessFlags()) && !visibility.libraries.contains(owner)
                && (member.accessFlags() & AccessFlags.ACC_ENUM) == 0);
        verifyMemberQualifier(owner, caller, member);
        var body = def.read(owner, method.name() + method.descriptor()).orElseThrow(IllegalArgumentException::new);
        require(Modifier.isStatic(body.accessFlags()) && body.signature().isEmpty() && body.exceptions().isEmpty());
    }

    // 表达式首段也可绑定到外围类及其继承字段. 逐层核对具名成员, 不靠截断二进制名猜测作用域.
    private void verifyQualifierScopes(String owner, String scope, String source) {
        while (true) {
            verifyQualifierRoot(owner, scope, source);
            if (!scope.contains("$")) {
                return;
            }
            scope = visibility.definition(scope).orElseThrow(IllegalArgumentException::new).memberClass(scope)
                    .orElseThrow(IllegalArgumentException::new).enclosing();
        }
    }

    // 静态成员类型的字段和方法共用限定名检查, 不允许中间段被同名字段遮蔽.
    private void verifyMemberQualifier(String owner, String caller, DexMemberClass member) {
        String source = visibility.type("L" + owner + ";", caller);
        verifyQualifierScopes(owner, caller, source);
        // 作为表达式时中间段也可能绑定到字段, 即使该字段上恰好有同名可调用方法.
        while (true) {
            String enclosing = member.enclosing();
            require(declarations.unshadowed(enclosing, member.simpleName()));
            if (!enclosing.contains("$")) {
                break;
            }
            member = visibility.definition(enclosing).flatMap(d -> d.memberClass(enclosing)).orElseThrow(IllegalArgumentException::new);
        }
    }

    // 只接受外部索引中直接声明的无参静态工厂. 限定名不得被成员类或任一外围作用域遮蔽.
    void verifyReferenceFactory(DexCode.Method target, String caller) {
        String owner = target.owner();
        require(!owner.contains("$") && visibility.libraries.contains(owner) && visibility.definition(owner).isEmpty());
        var resolved = declarations.method(owner, target.name(), target.descriptor(), caller, true)
                .orElseThrow(IllegalArgumentException::new);
        require(owner.equals(resolved.owner()) && Modifier.isPublic(resolved.accessFlags())
                && target.descriptor().startsWith("()L")
                && !visibility.libraries.genericMethod(owner, target.name() + target.descriptor()));
        // 源码显式转换为返回类型, 方法可见并不代表该类型也可见.
        String result = target.descriptor().substring(2);
        String type = result.substring(1, result.length() - 1);
        require(!type.contains("$") && visibility.definition(type).isEmpty());
        verifyStaticValueType(result, caller);
        visibility.verifyPackageRoot(type, caller);
        verifyQualifierScopes(owner, caller, DexTypes.sourceName(owner));
    }
}
