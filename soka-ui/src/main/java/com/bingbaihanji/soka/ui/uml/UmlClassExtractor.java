package com.bingbaihanji.soka.ui.uml;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureVisitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 用 ASM 从 class 字节码提取 {@link UmlClass}.
 * 类型名优先取泛型签名(signature),否则回退描述符.
 */
public final class UmlClassExtractor {

    private static final Logger log = LoggerFactory.getLogger(UmlClassExtractor.class);

    /** 无操作访问器,用于吞掉类级/方法级泛型声明(类型参数绑定) */
    private static final SignatureVisitor NO_OP = new SignatureVisitor(Opcodes.ASM9) {
    };

    private UmlClassExtractor() {
        throw new AssertionError("utility class");
    }

    // ======================== 访问器 ========================

    /** 解析 class 字节为 UML 类;输入为空或解析失败返回 null */
    public static UmlClass extract(String internalName, byte[] classBytes) {
        if (classBytes == null || classBytes.length == 0) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classBytes);
            UmlClassVisitor visitor = new UmlClassVisitor(internalName);
            reader.accept(visitor, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return visitor.build();
        } catch (RuntimeException e) {
            log.debug("UML 类提取失败: {}", internalName, e);
            return null;
        }
    }

    // ======================== 可见性 ========================

    private static Visibility visibility(int access) {
        if ((access & Opcodes.ACC_PUBLIC) != 0) {
            return Visibility.PUBLIC;
        }
        if ((access & Opcodes.ACC_PROTECTED) != 0) {
            return Visibility.PROTECTED;
        }
        if ((access & Opcodes.ACC_PRIVATE) != 0) {
            return Visibility.PRIVATE;
        }
        return Visibility.PACKAGE;
    }

    // ======================== 类型名渲染 ========================

    /** 字段类型:有泛型签名走签名渲染,否则描述符 */
    private static String readableType(String sigOrDesc) {
        try {
            if (sigOrDesc != null) {
                String rendered = renderTypeSignature(sigOrDesc);
                if (rendered != null && !rendered.isEmpty()) {
                    return rendered;
                }
            }
            if (sigOrDesc == null || sigOrDesc.isEmpty()) {
                return "";
            }
            return Type.getType(sigOrDesc).getClassName();
        } catch (RuntimeException e) {
            return sigOrDesc == null ? "" : sigOrDesc;
        }
    }

    private static List<String> methodParams(String signature, String descriptor) {
        List<String> fromDesc = new ArrayList<>();
        try {
            for (Type t : Type.getArgumentTypes(descriptor)) {
                fromDesc.add(t.getClassName());
            }
        } catch (RuntimeException e) {
            fromDesc.clear();
        }
        if (signature != null) {
            try {
                MethodSigParser parser = new MethodSigParser();
                new SignatureReader(signature).accept(parser);
                if (!parser.params().isEmpty()) {
                    return List.copyOf(parser.params());
                }
            } catch (RuntimeException ignored) {
                // 签名解析失败,回退描述符
            }
        }
        return List.copyOf(fromDesc);
    }

    private static String methodReturn(String signature, String descriptor) {
        try {
            if (signature != null) {
                MethodSigParser parser = new MethodSigParser();
                new SignatureReader(signature).accept(parser);
                String fromSig = parser.returnType();
                if (fromSig != null && !fromSig.isEmpty()) {
                    return fromSig;
                }
            }
            return Type.getReturnType(descriptor).getClassName();
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** 渲染纯类型签名(如 {@code Ljava/util/List<Lcom/Order;>;})为可读点分文本 */
    private static String renderTypeSignature(String signature) {
        var result = new StringBuilder();
        new SignatureReader(signature).acceptType(new SigBuilder(result::append));
        return result.toString();
    }

    // ======================== 泛型签名渲染 ========================

    private static String baseTypeName(char d) {
        return switch (d) {
            case 'B' -> "byte";
            case 'C' -> "char";
            case 'D' -> "double";
            case 'F' -> "float";
            case 'I' -> "int";
            case 'J' -> "long";
            case 'S' -> "short";
            case 'Z' -> "boolean";
            case 'V' -> "void";
            default -> String.valueOf(d);
        };
    }

    private static String simpleName(String internalName) {
        int idx = internalName.lastIndexOf('/');
        return idx >= 0 ? internalName.substring(idx + 1) : internalName;
    }

    private static String packageName(String internalName) {
        int idx = internalName.lastIndexOf('/');
        return idx < 0 ? "" : internalName.substring(0, idx).replace('/', '.');
    }

    private static final class UmlClassVisitor extends ClassVisitor {

        private final String expectedName;

        private final List<UmlField> fields = new ArrayList<>();

        private final List<UmlMethod> methods = new ArrayList<>();

        private final List<String> annotations = new ArrayList<>();

        private String internalName;

        private String signature;

        private int access;

        private String superName;

        private String[] interfaces;

        UmlClassVisitor(String expectedName) {
            super(Opcodes.ASM9);
            this.expectedName = expectedName;
        }

        @Override
        public void visit(int version, int access, String name, String signature,
                          String superName, String[] interfaces) {
            this.access = access;
            this.signature = signature;
            this.superName = superName;
            this.interfaces = interfaces == null ? new String[0] : interfaces;
            this.internalName = name != null ? name : expectedName;
        }

        @Override
        public org.objectweb.asm.AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            if (descriptor != null && descriptor.length() > 2
                    && descriptor.startsWith("L") && descriptor.endsWith(";")) {
                annotations.add(descriptor.substring(1, descriptor.length() - 1));
            }
            return null;
        }

        @Override
        public org.objectweb.asm.FieldVisitor visitField(int access, String name,
                                                         String descriptor, String signature, Object value) {
            if ((access & Opcodes.ACC_SYNTHETIC) != 0) {
                return null;
            }
            fields.add(new UmlField(
                    name,
                    readableType(signature != null ? signature : descriptor),
                    visibility(access),
                    (access & Opcodes.ACC_STATIC) != 0));
            return null;
        }

        @Override
        public org.objectweb.asm.MethodVisitor visitMethod(int access, String name,
                                                           String descriptor, String signature, String[] exceptions) {
            if ((access & Opcodes.ACC_SYNTHETIC) != 0 || "<clinit>".equals(name)) {
                return null;
            }
            // javac 生成的枚举 values()/valueOf(String) 并非 SYNTHETIC,需显式过滤(枚举内这两个名字被保留,无法用户重载)
            boolean isEnumClass = (this.access & Opcodes.ACC_ENUM) != 0;
            if (isEnumClass && ("values".equals(name) || "valueOf".equals(name))) {
                return null;
            }
            boolean isCtor = "<init>".equals(name);
            methods.add(new UmlMethod(
                    isCtor ? simpleName(internalName) : name,
                    methodParams(signature, descriptor),
                    isCtor ? "" : methodReturn(signature, descriptor),
                    visibility(access),
                    (access & Opcodes.ACC_STATIC) != 0,
                    (access & Opcodes.ACC_ABSTRACT) != 0,
                    isCtor));
            return null;
        }

        UmlClass build() {
            boolean isEnum = (access & Opcodes.ACC_ENUM) != 0;
            boolean isAnnotation = (access & Opcodes.ACC_ANNOTATION) != 0;
            boolean isInterface = (access & Opcodes.ACC_INTERFACE) != 0;
            boolean isRecord = (access & Opcodes.ACC_RECORD) != 0;
            ClassKind kind = isAnnotation ? ClassKind.ANNOTATION
                    : isEnum ? ClassKind.ENUM
                    : isInterface ? ClassKind.INTERFACE
                    : isRecord ? ClassKind.RECORD
                    : ClassKind.CLASS;
            String simple = internalName == null ? "" : simpleName(internalName);
            String pkg = internalName == null ? "" : packageName(internalName);
            return new UmlClass(internalName, pkg, simple, kind,
                    (access & Opcodes.ACC_ABSTRACT) != 0, (access & Opcodes.ACC_FINAL) != 0, true,
                    List.copyOf(fields), List.copyOf(methods),
                    superName, List.of(interfaces), List.copyOf(annotations));
        }
    }

    /** 每个类型独立收集数组维度和泛型参数, 不依赖基元或类型变量的 visitEnd 回调. */
    private static final class SigBuilder extends SignatureVisitor {
        private final StringBuilder text = new StringBuilder();
        private final Consumer<String> sink;
        private int dimensions;
        private boolean arguments;

        SigBuilder(Consumer<String> sink) {
            super(Opcodes.ASM9);
            this.sink = sink;
        }

        @Override
        public SignatureVisitor visitArrayType() {
            dimensions++;
            return this;
        }

        @Override
        public void visitBaseType(char descriptor) {
            finish(baseTypeName(descriptor));
        }

        @Override
        public void visitTypeVariable(String name) {
            finish(name);
        }

        @Override
        public void visitClassType(String name) {
            text.append(name.replace('/', '.'));
        }

        @Override
        public void visitInnerClassType(String name) {
            closeArguments();
            text.append('$').append(name);
        }

        @Override
        public void visitTypeArgument() {
            startArgument();
            text.append('?');
        }

        @Override
        public SignatureVisitor visitTypeArgument(char wildcard) {
            startArgument();
            if (wildcard == SignatureVisitor.EXTENDS) {
                text.append("? extends ");
            } else if (wildcard == SignatureVisitor.SUPER) {
                text.append("? super ");
            }
            return new SigBuilder(text::append);
        }

        // 每个嵌套类可分别拥有自己的类型参数.
        private void startArgument() {
            text.append(arguments ? ", " : "<");
            arguments = true;
        }

        // 在类型结束或进入嵌套类时闭合尖括号.
        private void closeArguments() {
            if (arguments) {
                text.append('>');
                arguments = false;
            }
        }

        @Override
        public void visitEnd() {
            closeArguments();
            finish(text.toString());
        }

        // 每个类型只向上层提交一次.
        private void finish(String type) {
            sink.accept(type + "[]".repeat(dimensions));
        }
    }

    /** 分别收集方法参数和返回值, 不将类型参数声明当成方法参数. */
    private static final class MethodSigParser extends SignatureVisitor {

        private final List<String> params = new ArrayList<>();

        private String returnType = "";

        MethodSigParser() {
            super(Opcodes.ASM9);
        }

        @Override
        public void visitFormalTypeParameter(String name) {
            // 忽略类型参数声明
        }

        @Override
        public SignatureVisitor visitClassBound() {
            return NO_OP;
        }

        @Override
        public SignatureVisitor visitInterfaceBound() {
            return NO_OP;
        }

        @Override
        public SignatureVisitor visitParameterType() {
            return new SigBuilder(params::add);
        }

        @Override
        public SignatureVisitor visitReturnType() {
            return new SigBuilder(s -> returnType = s);
        }

        List<String> params() {
            return List.copyOf(params);
        }

        String returnType() {
            return returnType;
        }
    }
}
