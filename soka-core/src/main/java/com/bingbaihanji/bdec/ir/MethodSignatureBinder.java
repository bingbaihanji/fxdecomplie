package com.bingbaihanji.bdec.ir;

import com.bingbaihanji.bdec.DecompileContext;
import com.bingbaihanji.bdec.bytecode.model.AccessFlags;
import com.bingbaihanji.bdec.bytecode.model.ClassFileModel;
import com.bingbaihanji.bdec.bytecode.model.MethodModel;
import com.bingbaihanji.bdec.bytecode.opcode.Opcode;
import com.bingbaihanji.bdec.bytecode.parser.ClassFileReader;
import com.bingbaihanji.bdec.bytecode.parser.SignatureParser;
import com.bingbaihanji.bdec.semantic.SemanticAnnotation;
import com.bingbaihanji.bdec.semantic.SemanticTag;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.type.TypeKind;
import com.bingbaihanji.bdec.type.TypeResolver;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 解析方法泛型签名, 并将类型变量绑定到调用点的接收者和实参. */
final class MethodSignatureBinder {

    // 当前类提供类类型参数和自类方法的签名.
    private final ClassFileModel selfClass;

    // 跨类查找时用于加载声明类字节码, 可为空.
    private final DecompileContext decompileContext;

    // 绑定本次 IR 构建使用的类和上下文.
    MethodSignatureBinder(ClassFileModel selfClass, DecompileContext decompileContext) {
        this.selfClass = selfClass;
        this.decompileContext = decompileContext;
    }

    /**
     * {@code this} 的类型:自类泛型形态(如 {@code Cache<K,V>}).
     *
     * <p>从类 Signature 属性提取类型参数名,构造
     * {@code TYPE_VARIABLE(K)} 作为类型实参;无签名或解析失败时
     * 回退 Object(保持旧行为).</p>
     */
    JavaType selfType() {
        if (selfClass != null) {
            String sig = selfClass.signature();
            if (sig != null && !sig.isEmpty()) {
                try {
                    List<String> typeParams = SignatureParser.extractTypeParams(sig);
                    if (!typeParams.isEmpty()) {
                        String internal = selfClass.internalName();
                        List<JavaType> args = new ArrayList<>(typeParams.size());
                        for (String tp : typeParams) {
                            args.add(JavaType.typeVariable(tp));
                        }
                        return new JavaType(TypeKind.CLASS, internal,
                                "L" + internal + ";", args, 0);
                    }
                } catch (Exception ignored) {
                    // 签名解析失败:回退 Object
                }
            }
        }
        return JavaType.classType("java/lang/Object");
    }

    /** 方法签名中的泛型参数类型(含类型变量,如 (TK;TV;) -> [K, V]);无签名返回 null. */
    static JavaType[] genericParamTypes(MethodModel method) {
        String sig = method.signature();
        if (sig == null || sig.isEmpty()) {
            return null;
        }
        try {
            JavaType[] parts = SignatureParser.parseMethodSignature(sig);
            if (parts == null || parts.length < 1) {
                return null;
            }
            return Arrays.copyOfRange(parts, 0, parts.length - 1);
        } catch (Exception ignored) {
            return null;
        }
    }

    // 先推断返回类型, 再绑定供调用点强转使用的泛型参数.
    Binding bind(Opcode op, Value receiver, String declaringClass, String methodName, String methodDesc,
                 JavaType returnType, JavaType[] paramTypes, List<Value> args) {
        List<JavaType> genericParams = null;
        if (op != Opcode.INVOKESTATIC && receiver != null) {
            // 实例方法:接收者的类型实参替换类类型变量
            // (如 List<String> l 的 l.get(0) -> String,供冗余强转抑制)
            JavaType recvType = receiver instanceof Variable rv && rv.genericType() != null
                    ? rv.genericType() : receiver.type();
            returnType = GenericMethodResolver.inferInstanceReturnType(declaringClass,
                    methodName, recvType, returnType, paramTypes, args);
            // 声明类方法:被反编译的类自身方法(如 Cache<K,V> 接口的 get)或
            // 上下文可加载的类(如匿名类的外层 ArrayMap)的泛型签名在 ClassFileModel
            // 中可得,反射路径不覆盖用户类, 据此把 this.get(key) 返回类型还原为 V
            // (否则擦除为 Object).仅实例调用(静态方法无接收者,类类型变量不适用,
            // 且 receiver==null 时取 receiver.type() 会 NPE 损坏方法 IR).
            if (declaringClass != null && methodName != null && methodDesc != null) {
                SelfMethodSig sig = findDeclaredMethodSignature(
                        declaringClass, methodName, methodDesc);
                if (sig != null) {
                    // 仅当前类的方法签名含类类型参数(跨类加载的 ArrayMap 签名
                    // 无此上下文,类类型变量不参与返回推断,参数强转不受影响)
                    String classSig = declaringClass.equals(selfClass != null
                            ? selfClass.internalName() : null)
                            ? selfClass.signature() : null;
                    JavaType sigRet = GenericMethodResolver.inferFromSignature(
                            sig.paramTypes(), sig.returnType(),
                            classTypeParams(classSig),
                            recvType, returnType, args);
                    if (sigRet != null) {
                        returnType = sigRet;
                    }
                    // 记录泛型参数类型,供 ExprTranslator 对擦除为 Object 的
                    // 实参插入 (K)/(V) 强转(如 readObject 的 put(key,value)).
                    // 跨类(JDK)方法形参须绑定到接收者类型实参:Predicate.test 的
                    // T 在调用类不在作用域,直接记录会插 (T) 未定义变量;绑定为
                    // ? super E 后经 wildcardBound 转 E.自类路径(类签名可得)
                    // 恒等绑定保留在作用域类型变量.无法绑定(原始接收者/反射失败)
                    // 返回 null -> 不设泛型参数(避免未绑定类型变量强转).
                    JavaType[] boundParams = GenericMethodResolver.bindParamsToReceiver(
                            sig.paramTypes(),
                            classTypeParams(classSig),
                            declaringClass, recvType);
                    genericParams = boundParams != null
                            ? Arrays.asList(boundParams) : null;
                } else if (declaringClass.startsWith("java/")
                        || declaringClass.startsWith("javax/")) {
                    // JDK 实例方法的参数泛型绑定:如 List<T>.add(T) 的 T 经
                    // 接收者 List<T> 绑定为 T,实参擦除为 WorldObject 时
                    // ExprTranslator 插入 (T) 强转.
                    JavaType[] gp = GenericMethodResolver.genericParamTypes(
                            declaringClass, methodName, paramTypes);
                    if (gp != null) {
                        JavaType[] boundParams = GenericMethodResolver.bindParamsToReceiver(
                                gp, null, declaringClass, recvType);
                        genericParams = boundParams != null
                                ? Arrays.asList(boundParams) : null;
                    }
                }
            }
        } else {
            returnType = GenericMethodResolver.inferGenericReturnType(declaringClass, methodName,
                    returnType, paramTypes, args);
        }
        return new Binding(returnType, genericParams);
    }

    /** 推断出的 {@code List<String>.get} 等可能令 javac 改选更窄的重载. 仅保护有确切描述符的普通方法. */
    void preserveObjectOverload(IrInstruction call, String name, String descriptor, JavaType[] params) {
        boolean found = false;
        Set<Integer> positions = new HashSet<>();
        for (var method : selfClass.methods()) {
            if (!method.name().equals(name) || (method.accessFlags() & AccessFlags.ACC_BRIDGE) != 0) {
                continue;
            }
            if (descriptor.equals(method.descriptor())) {
                found = method.signature() == null || method.signature().isEmpty();
                continue;
            }
            var other = TypeResolver.parseMethodParameterTypes(method.descriptor());
            if (other.length != params.length) {
                continue;
            }
            for (int i = 0; i < params.length; i++) {
                if ("java/lang/Object".equals(params[i].internalName()) && !params[i].equals(other[i])) {
                    positions.add(i);
                }
            }
        }
        if (found && !positions.isEmpty()) {
            call.addAnnotation(SemanticAnnotation.of(SemanticTag.OBJECT_OVERLOAD_ARGS,
                    "positions", Set.copyOf(positions)));
        }
    }

    /**
     * 声明类方法签名查找:按 (声明类, 方法名, 描述符) 定位方法,取 Signature
     * 属性(如 {@code (TK;)TV;})解析出含类型变量的参数/返回类型.先在当前类
     * (selfClass)中查,再尝试经 {@link DecompileContext} 加载声明类字节码
     * (覆盖匿名类调用外层类方法等跨类场景).匹配失败/无签名返回 {@code null}.
     * 调用方分别做返回类型推断(经 {@link GenericMethodResolver#inferFromSignature})
     * 与参数强转(记录泛型参数).
     */
    private SelfMethodSig findDeclaredMethodSignature(String declaringClass,
                                                      String methodName, String descriptor) {
        if (declaringClass == null) {
            return null;
        }
        String selfName = selfClass != null ? selfClass.internalName() : null;
        if (declaringClass.equals(selfName)) {
            SelfMethodSig self = findInModel(selfClass, methodName, descriptor);
            if (self != null) {
                return self;
            }
        }
        // 跨类:匿名类调用外层方法等, 经 context 加载声明类字节码解析签名
        if (decompileContext != null && !declaringClass.equals(selfName)) {
            try {
                byte[] bytes = decompileContext.loadClassBytes(declaringClass);
                if (bytes != null) {
                    ClassFileModel cfm = new ClassFileReader().read(declaringClass, bytes);
                    return findInModel(cfm, methodName, descriptor);
                }
            } catch (Exception ignored) {
                // 加载/解析失败:保持默认行为
            }
        }
        return null;
    }

    /** 在给定类文件模型中按 (方法名, 描述符) 查找方法泛型签名. */
    private static SelfMethodSig findInModel(ClassFileModel model, String methodName,
                                             String descriptor) {
        if (model == null) {
            return null;
        }
        for (MethodModel m : model.methods()) {
            if (!methodName.equals(m.name()) || !descriptor.equals(m.descriptor())) {
                continue;
            }
            String sig = m.signature();
            if (sig == null || sig.isEmpty()) {
                return null;
            }
            try {
                JavaType[] parts = SignatureParser.parseMethodSignature(sig);
                if (parts == null || parts.length < 1) {
                    return null;
                }
                JavaType[] sigParams = Arrays.copyOfRange(parts, 0, parts.length - 1);
                return new SelfMethodSig(sigParams, parts[parts.length - 1]);
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * 类签名中的类型参数(如 {@code [K, V]}).
     */
    private static JavaType[] classTypeParams(String classSignature) {
        if (classSignature == null || classSignature.isEmpty()) {
            return new JavaType[0];
        }
        List<String> names = SignatureParser.extractTypeParams(classSignature);
        JavaType[] result = new JavaType[names.size()];
        for (int i = 0; i < names.size(); i++) {
            result[i] = JavaType.typeVariable(names.get(i));
        }
        return result;
    }

    /** 单次调用的绑定结果, 未绑定泛型参数时 genericParams 为 null. */
    record Binding(JavaType returnType, List<JavaType> genericParams) {
    }

    /** 自类方法的泛型签名:参数类型与返回类型(含类型变量). */
    private record SelfMethodSig(JavaType[] paramTypes, JavaType returnType) {
    }
}
