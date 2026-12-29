package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.function.Predicate;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 单方法和整类共用的 View.BaseSavedState 声明证据, 不补造缺失的 SDK 父边. */
final class DexSavedStateParent {
    // 只为这条静态成员父边开放嵌套类型, 不能凭 Android 包名前缀推断成员身份.
    static final String BASE = "android/view/View$BaseSavedState";
    private static final String ABS = "android/view/AbsSavedState";
    private static final String CONTRACT = "android/os/Parcelable";
    private static final String OBJECT = "java/lang/Object";
    private static final String WRITE = "(Landroid/os/Parcel;I)V";
    private static final int CREATOR_FLAGS = Modifier.PUBLIC | Modifier.STATIC | Modifier.FINAL;

    private DexSavedStateParent() {
        throw new AssertionError();
    }

    // 只认实际库声明. DEX 同名定义和平台回退节点都不能作为继承或方法分派证据.
    static void verifySdk(DexClassPath sdk, Predicate<String> local) {
        for (String name : List.of(BASE, ABS, CONTRACT, OBJECT, "android/view/View", "android/os/Parcel")) {
            require(!local.test(name) && sdk.plainType(name));
        }
        require(sdk.publicStaticMemberClass(BASE));
        var view = type(sdk, "android/view/View", Modifier.PUBLIC);
        var parcel = type(sdk, "android/os/Parcel", Modifier.PUBLIC | Modifier.FINAL);
        var base = type(sdk, BASE, Modifier.PUBLIC);
        var abs = type(sdk, ABS, Modifier.PUBLIC | Modifier.ABSTRACT);
        var contract = type(sdk, CONTRACT, Modifier.PUBLIC | Modifier.INTERFACE | Modifier.ABSTRACT);
        var object = type(sdk, OBJECT, Modifier.PUBLIC);
        require(OBJECT.equals(view.parent()) && ABS.equals(base.parent()) && base.interfaces().isEmpty()
                && OBJECT.equals(abs.parent()) && abs.interfaces().equals(List.of(CONTRACT))
                && OBJECT.equals(contract.parent()) && contract.interfaces().isEmpty()
                && OBJECT.equals(parcel.parent()) && parcel.interfaces().isEmpty()
                && object.parent() == null && object.interfaces().isEmpty());
        // 不能用祖父类的同名实现代替直接父类的 writeToParcel, 也不能漏掉另一项接口义务.
        method(sdk, BASE, "writeToParcel", WRITE, Modifier.PUBLIC);
        method(sdk, ABS, "writeToParcel", WRITE, Modifier.PUBLIC);
        method(sdk, ABS, "describeContents", "()I", Modifier.PUBLIC);
        method(sdk, CONTRACT, "describeContents", "()I", Modifier.PUBLIC | Modifier.ABSTRACT);
        method(sdk, CONTRACT, "writeToParcel", WRITE, Modifier.PUBLIC | Modifier.ABSTRACT);
    }

    // ACC_SUPER 不是源码修饰符, 其余标志必须和 SDK 类型种类一致.
    private static DexHierarchy.Node type(DexClassPath sdk, String name, int flags) {
        var node = sdk.node(name).orElseThrow(IllegalArgumentException::new);
        require((node.flags() & ~AccessFlags.ACC_SUPER) == flags);
        return node;
    }

    // 同一擦除原型必须唯一, 且不存在未表达的类型变量或异常声明.
    private static void method(DexClassPath sdk, String owner, String name, String descriptor, int flags) {
        var node = sdk.node(owner).orElseThrow(IllegalArgumentException::new);
        var expected = new DexCode.Method(owner, name, descriptor, flags);
        require(node.methods().stream().filter(m -> m.name().equals(name) && m.descriptor().equals(descriptor))
                .toList().equals(List.of(expected)) && !sdk.genericMethod(owner, name + descriptor)
                && sdk.exceptions(owner, name + descriptor).isEmpty());
    }

    // 公开的两个单参数构造器分别对应读取和保存, 不推测带 ClassLoader 的重载.
    static void verifyConstructor(String descriptor, int flags) {
        require(flags == (Modifier.PUBLIC | DexMemberFlags.ACC_CONSTRUCTOR)
                && (descriptor.equals("(Landroid/os/Parcel;)V") || descriptor.equals("(Landroid/os/Parcelable;)V")));
    }

    // 泛型字段已在读取时核准. 这里只允许同一状态类型的静态常量遮蔽两级 SDK 创建器.
    static boolean hasCreator(String owner, DexWorkspace workspace, DexClassLayout layout) {
        var fields = layout.fields().stream().filter(f -> f.name().equals("CREATOR")).toList();
        if (fields.isEmpty()) {
            return false;
        }
        var field = fields.getFirst();
        String state = workspace.type("L" + owner + ";", owner);
        require(fields.size() == 1 && field.flags() == CREATOR_FLAGS && !field.initialized()
                && field.descriptor().equals(DexParcelableCreator.DESCRIPTOR)
                && field.sourceType().equals("android.os.Parcelable.Creator<" + state + ">")
                && layout.methods().stream().filter(m -> m.key().equals("<clinit>()V")).count() == 1);
        for (String name : List.of(BASE, ABS)) {
            var node = workspace.libraries().node(name).orElseThrow(IllegalArgumentException::new);
            var inherited = node.fields().stream().filter(f -> f.name().equals("CREATOR")).toList();
            require(inherited.size() == 1 && hidesCreator(inherited.getFirst()));
        }
        return true;
    }

    // 其他祖先的同名字段仍适用通常的隐藏限制.
    static boolean hidesCreator(DexHierarchy.Member field) {
        return (field.owner().equals(BASE) || field.owner().equals(ABS)) && field.name().equals("CREATOR")
                && field.flags() == CREATOR_FLAGS && field.descriptor().equals(DexParcelableCreator.DESCRIPTOR);
    }
}
