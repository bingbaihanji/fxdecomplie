package com.bingbaihanji.soka.service.navigation;

import com.bingbaihanji.soka.api.util.ClassNameUtil;
import com.bingbaihanji.soka.constants.RenameTypes;
import com.bingbaihanji.soka.rename.RenameEntry;
import com.bingbaihanji.soka.rename.RenameService;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver.Symbol;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 单次导航的名称快照. 只重映射 javac 看到的内存签名, 不更改工作区字节码. */
final class NavigationNames extends Remapper {
    private final Map<String, String> classes = new HashMap<>();
    private final Map<String, String> originals = new HashMap<>();
    private final Map<Member, String> members = new HashMap<>();
    private final Map<Member, String> originalMembers = new HashMap<>();

    private record Member(String owner, String type, String name, String descriptor) { }

    NavigationNames(String hash) {
        super(Opcodes.ASM9);
        if (hash == null || hash.isBlank()) {
            return;
        }
        List<RenameEntry> entries = RenameService.loadAll(hash);
        for (var entry : entries) {
            String owner = ClassNameUtil.normalizeInternalName(entry.className());
            if (RenameTypes.CLASS.equals(entry.type())) {
                String display = ClassNameUtil.normalizeInternalName(entry.displayInternalName());
                classes.put(owner, display);
                originals.merge(display, owner, NavigationNames::unique);
            } else if (RenameTypes.FIELD.equals(entry.type()) || RenameTypes.METHOD.equals(entry.type())) {
                members.put(new Member(owner, entry.type(), entry.oldName(), entry.desc()), entry.newName());
                originalMembers.merge(new Member(owner, entry.type(), entry.newName(), entry.desc()),
                        entry.oldName(), NavigationNames::unique);
            }
        }
    }

    /** 反向映射冲突时以空值标记歧义. */
    private static String unique(String first, String next) {
        return first.equals(next) ? first : "";
    }

    @Override
    public String map(String name) {
        return classes.getOrDefault(name, name);
    }

    @Override
    public String mapFieldName(String owner, String name, String desc) {
        return member(members, owner, RenameTypes.FIELD, name, desc);
    }

    @Override
    public String mapMethodName(String owner, String name, String desc) {
        return member(members, owner, RenameTypes.METHOD, name, desc);
    }

    /** 兼容旧版未保存描述符的重命名记录. */
    private static String member(Map<Member, String> map, String owner, String type, String name, String desc) {
        return map.getOrDefault(new Member(owner, type, name, desc),
                map.getOrDefault(new Member(owner, type, name, ""), name));
    }

    /** 将语义分析得到的显示符号还原成字节码查询键. */
    Symbol original(Symbol symbol) {
        if (symbol == null || classes.isEmpty() && members.isEmpty()) {
            return symbol;
        }
        if (symbol.descriptor().contains("?")) {
            return null;
        }
        String owner = originals.getOrDefault(symbol.owner(), symbol.owner());
        if (owner.isBlank()) {
            return null;
        }
        if (symbol.name().isEmpty()) {
            return new Symbol(owner, "", "");
        }
        Remapper reverse = new Remapper(Opcodes.ASM9) {
            @Override
            public String map(String name) {
                return originals.getOrDefault(name, name);
            }
        };
        boolean method = symbol.descriptor().startsWith("(");
        String desc = method ? reverse.mapMethodDesc(symbol.descriptor()) : reverse.mapDesc(symbol.descriptor());
        String name = member(originalMembers, owner, method ? RenameTypes.METHOD : RenameTypes.FIELD,
                symbol.name(), desc);
        return name.isEmpty() || desc.contains("L;") ? null : new Symbol(owner, name, desc);
    }

    /** 仅保留分析签名需要的部分, 绝不加载或执行原始类. */
    byte[] headers(byte[] bytes) {
        if (classes.isEmpty() && members.isEmpty()) {
            return bytes;
        }
        var writer = new ClassWriter(0);
        new ClassReader(bytes).accept(new ClassRemapper(writer, this), ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
        return writer.toByteArray();
    }
}
