package com.bingbaihanji.soka.plugins.mcp.tool;

import com.bingbaihanji.soka.bytecode.ClassFileMetadata;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.util.Textifier;
import org.objectweb.asm.util.TraceMethodVisitor;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 方法定位,反编译源码切片与单方法字节码提取.
 *
 * @author bingbaihanji
 */
public final class JavaMethodExtractor {

    private static final int ASM_API = Opcodes.ASM9;

    private JavaMethodExtractor() {
        throw new AssertionError("utility class");
    }

    /**
     * 解析方法名或 JVM 方法描述符;重载且无法消歧时抛出 AMBIGUOUS_METHOD.
     */
    public static MethodMatch resolve(ClassFileMetadata metadata, String requested) {
        if (metadata == null) {
            throw new McpToolException("CLASS_NOT_FOUND", "Class metadata is unavailable", Map.of());
        }
        return resolveMembers(metadata.methods(), requested);
    }

    // 原生 DEX 索引已经提供精确方法描述符, 无需为了选择重载转换 class.
    static MethodMatch resolveMembers(List<ClassFileMetadata.MemberInfo> methods, String requested) {
        String query = requested == null ? "" : requested.strip();
        if (query.isEmpty()) {
            throw new McpToolException("INVALID_ARGUMENT", "method is required", Map.of());
        }
        int paren = query.indexOf('(');
        String name = paren < 0 ? query : query.substring(0, paren).strip();
        String suffix = paren < 0 ? "" : query.substring(paren);
        var candidates = methods.stream()
                .filter(member -> name.isEmpty() || member.name().equals(name))
                .filter(member -> suffix.isEmpty() || member.descriptor().equals(suffix))
                .toList();
        if (candidates.isEmpty()) {
            throw methodNotFound(query);
        }
        if (candidates.size() != 1) {
            throw ambiguous(query, candidates);
        }
        var member = candidates.getFirst();
        return new MethodMatch(member.name(), member.descriptor());
    }

    // 构造方法未找到异常
    private static McpToolException methodNotFound(String method) {
        return new McpToolException("METHOD_NOT_FOUND",
                "Method not found: " + method, Map.of("method", method));
    }

    // 构造方法重载歧义异常
    private static McpToolException ambiguous(String name,
                                              List<ClassFileMetadata.MemberInfo> candidates) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (ClassFileMetadata.MemberInfo member : candidates) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", member.name());
            item.put("descriptor", member.descriptor());
            item.put("accessFlags", member.accessFlags());
            items.add(item);
        }
        return new McpToolException("AMBIGUOUS_METHOD",
                "Method name is ambiguous: " + name,
                Map.of("method", name, "candidates", items));
    }

    /** 从完整反编译源码中切出目标方法,返回绝对行号. */
    public static SourceSlice extractSource(String source, ClassFileMetadata metadata,
                                            MethodMatch match) {
        return extractSource(source, metadata, match, null);
    }

    /** 从完整反编译源码中切出目标方法,可传入重命名后的可见方法名. */
    public static SourceSlice extractSource(String source, ClassFileMetadata metadata,
                                            MethodMatch match, String visibleName) {
        return extractSource(source, metadata.internalName(), match, visibleName, WorkspaceIndex.EMPTY, null);
    }

    /** 按二进制类名和 JVM 签名匹配, 同参数数量的重载也不能相互替代. */
    public static SourceSlice extractSource(String source, String owner, MethodMatch match,
                                            String visibleName, WorkspaceIndex index, String workspaceHash) {
        String normalized = source == null ? "" : source.replace("\r\n", "\n").replace('\r', '\n');
        String name = match.name().startsWith("<") || visibleName == null || visibleName.isBlank()
                ? match.name() : visibleName;
        var symbol = new JavaSymbolResolver.Symbol(owner, name, match.descriptor());
        var declaration = JavaSymbolResolver.declaration(normalized, index, symbol, workspaceHash);
        if (declaration == null) {
            throw methodNotFound(symbol.query());
        }
        int startLine = 1 + (int) normalized.substring(0, declaration.start()).chars().filter(c -> c == '\n').count();
        return new SourceSlice(normalized.substring(declaration.start(), declaration.end()),
                startLine, declaration.endLine());
    }

    /** 只提取目标方法的 ASM 文本. */
    public static String extractBytecode(byte[] classBytes, MethodMatch match) {
        if (classBytes == null || classBytes.length == 0) {
            throw new McpToolException("METHOD_NOT_FOUND",
                    "Class bytes are unavailable", Map.of("method", match.name()));
        }
        try {
            Textifier textifier = new Textifier();
            ClassVisitor visitor = new ClassVisitor(ASM_API) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    if (name.equals(match.name()) && descriptor.equals(match.descriptor())) {
                        textifier.visitMethod(access, name, descriptor, signature, exceptions);
                        return new TraceMethodVisitor(textifier);
                    }
                    return null;
                }
            };
            new ClassReader(classBytes).accept(visitor, 0);
            StringWriter buffer = new StringWriter();
            textifier.print(new PrintWriter(buffer));
            String text = buffer.toString();
            if (text.isBlank()) {
                throw methodNotFound(match.name() + match.descriptor());
            }
            return text;
        } catch (McpToolException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new McpToolException("METHOD_BYTECODE_FAILED",
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
                    Map.of("method", match.name(), "descriptor", match.descriptor()));
        }
    }

    /** 一次方法匹配结果. */
    public record MethodMatch(String name, String descriptor) {
    }

    /** 源码切片与绝对行号. */
    public record SourceSlice(String content, int startLine, int endLine) {
    }
}
