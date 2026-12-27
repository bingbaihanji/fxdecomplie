package com.bingbaihanji.soka.decompiler.bdec;

import com.bingbaihanji.soka.decompiler.BdecDecompiler;
import com.bingbaihanji.soka.decompiler.DecompileOutcome;
import com.bingbaihanji.soka.decompiler.FailureKind;
import com.bingbaihanji.soka.api.decompiler.Decompiler;
import com.bingbaihanji.soka.api.decompiler.DecompilerContext;
import com.bingbaihanji.soka.decompiler.DecompilerFactory;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("BdecDecompiler")
class BdecDecompilerTest {

    /** 用 ASM 生成一个简单类的字节码 */
    private static byte[] simpleClassBytes(String internalName) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, internalName,
                null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "hello", "()V", null, null);
        mv.visitCode();
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    @DisplayName("简单类输出完整源码, 带异常边的多入口循环输出部分结果")
    void shouldDecompileSimpleClass() {
        Decompiler bdec = new BdecDecompiler();
        byte[] bytes = simpleClassBytes("com/example/Simple");

        String source = bdec.decompileType("com.example.Simple", bytes,
                DecompilerContext.EMPTY);

        assertNotNull(source, "源码不应为 null");
        assertFalse(source.isBlank(), "源码不应为空白");
        assertFalse(source.startsWith("// Bdec Error:"),
                "成功反编译不应返回 Bdec Error");
        assertTrue(DecompileOutcome.classify(source, DecompilerTypeEnum.BDEC) instanceof DecompileOutcome.Success);

        // 两个循环入口共享一个异常处理器. 伪代码可供排查, 不应作为成功结果缓存.
        var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(Opcodes.V25, Opcodes.ACC_PUBLIC, "TwoEntries", null, "java/lang/Object", null);
        var method = writer.visitMethod(Opcodes.ACC_STATIC, "run", "(I)V", null, null);
        var start = new Label();
        var left = new Label();
        var right = new Label();
        var handler = new Label();
        method.visitCode();
        method.visitTryCatchBlock(start, handler, handler, "java/lang/Exception");
        method.visitLabel(start);
        method.visitVarInsn(Opcodes.ILOAD, 0);
        method.visitJumpInsn(Opcodes.IFEQ, right);
        method.visitLabel(left);
        method.visitIincInsn(0, -1);
        method.visitLabel(right);
        method.visitVarInsn(Opcodes.ILOAD, 0);
        method.visitJumpInsn(Opcodes.IFGT, left);
        method.visitInsn(Opcodes.RETURN);
        method.visitLabel(handler);
        method.visitInsn(Opcodes.ATHROW);
        method.visitMaxs(0, 0);
        method.visitEnd();
        writer.visitEnd();
        String partial = bdec.decompileType("TwoEntries", writer.toByteArray(), DecompilerContext.EMPTY);
        assertTrue(DecompileOutcome.classify(partial, DecompilerTypeEnum.BDEC) instanceof DecompileOutcome.Failure f
                && f.kind() == FailureKind.PARTIAL, partial);
        assertTrue(partial.contains("irreducible cfg: run(I)V") && partial.contains("exception edges omitted"), partial);
    }

    @Test
    @DisplayName("空字节码应返回 Bdec Error 文本")
    void shouldReturnErrorOnNullBytes() {
        Decompiler bdec = new BdecDecompiler();

        String source = bdec.decompileType("com.example.Missing", null,
                DecompilerContext.EMPTY);

        assertTrue(source.startsWith("// Bdec Error:"), "应以 Bdec Error 开头");
    }

    @Test
    @DisplayName("工厂应能创建 BDEC 引擎")
    void shouldRegisterInFactory() {
        Decompiler engine = DecompilerFactory.getDecompiler(DecompilerTypeEnum.BDEC);
        assertNotNull(engine, "BDEC 引擎不应为 null");
        assertEquals(DecompilerTypeEnum.BDEC, engine.getType());
        assertEquals("bdec", engine.getName());
    }
}
