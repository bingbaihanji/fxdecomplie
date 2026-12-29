package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;
import static com.bingbaihanji.bdec.dex.DexTables.MAX_MEMBER_NAME;
import static com.bingbaihanji.bdec.dex.DexMemberFlags.dispatch;
import static com.bingbaihanji.bdec.dex.DexMemberFlags.validMethodFlags;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/** 按指令宽度收集当前方法的引用, 不把引用表项误当作已确认的外部声明. */
final class DexReferenceReader {
    private final ByteBuffer dex;
    private final DexTables tables;

    // 只使用所属文件的局部索引, 不跨文件复用引用编号.
    DexReferenceReader(ByteBuffer dex, DexTables tables) {
        this.dex = dex;
        this.tables = tables;
    }

    /** 当前方法用到的四张引用表, 不含文件游标和其他方法的状态. */
    record References(Map<Integer, DexCode.Method> methods, Map<Integer, String> types,
                      Map<Integer, String> strings, Map<Integer, DexCode.FieldRef> fields) {}

    // 扫描完整指令, 同一 method_id 只解析一次. 遇到未知宽度时不跨过边界猜测引用.
    References read(short[] units, int classEntry, Map<Integer, Integer> declarations) {
        var allocations = new HashMap<Integer, String>();
        var literals = new HashMap<Integer, String>();
        var refs = new HashMap<Integer, DexCode.FieldRef>();
        var calls = new HashMap<Integer, Integer>();
        for (int pc = 0; pc < units.length;) {
            int op = units[pc] & 0xff;
            int invokeWidth = DexInvokeDecoder.typedWidth(op);
            int width = invokeWidth != 0 ? invokeWidth : nonInvokeWidth(units[pc]);
            if (width == 0 || width > units.length - pc) {
                break;
            }
            if ((op == 0x1f || op == 0x20) && units.length <= 512) {
                int id = Short.toUnsignedInt(units[pc + 1]);
                String descriptor = tables.typeText(id);
                require(DexTypes.validType(descriptor));
                allocations.put(id, descriptor.startsWith("[") ? descriptor : tables.classOwner(id));
            } else if (op == 0x1c || op == 0x22) {
                allocations.computeIfAbsent(Short.toUnsignedInt(units[pc + 1]), tables::classOwner);
            } else if ((op == 0x23 || DexFilledArray.supports(op)) && units.length <= 512) {
                int id = Short.toUnsignedInt(units[pc + 1]);
                String descriptor = tables.typeText(id);
                require(descriptor.startsWith("[") && DexTypes.validType(descriptor));
                allocations.put(id, descriptor);
            } else if (op == 0x1a && units.length <= 512) {
                int index = Short.toUnsignedInt(units[pc + 1]);
                String value = tables.memberText(index, 4096);
                if (!value.isEmpty() || tables.stringMatches(index, "")) {
                    literals.put(index, value);
                }
            } else if (op >= 0x52 && op <= 0x6d && units.length <= 512) {
                int index = Short.toUnsignedInt(units[pc + 1]);
                int field = tables.fields.at(index);
                String name = tables.memberText(dex.getInt(field + 4), MAX_MEMBER_NAME);
                String descriptor = tables.typeText(dex.getChar(field + 2));
                if (DexTypes.validName(name) && DexTypes.validType(descriptor)) {
                    refs.put(index, new DexCode.FieldRef(tables.classOwner(dex.getChar(field)), name, descriptor));
                }
            } else if (invokeWidth != 0) {
                // 3rc 与 35c 分派顺序相同. 同一目标的分派互相冲突时不提供引用.
                int kind = op >= 0x74 ? op - 6 : op;
                calls.merge(Short.toUnsignedInt(units[pc + 1]), kind, (a, b) -> a.equals(b) ? a : -1);
            }
            pc += width;
        }
        var methods = resolveCalls(calls, classEntry, declarations);
        return new References(Map.copyOf(methods), Map.copyOf(allocations), Map.copyOf(literals), Map.copyOf(refs));
    }

    // 本类调用依赖完整声明表. 仅无法在本类定位的虚调用允许延后核验继承关系.
    private Map<Integer, DexCode.Method> resolveCalls(Map<Integer, Integer> calls, int classEntry,
                                                       Map<Integer, Integer> declarations) {
        var references = new HashMap<Integer, DexCode.Method>();
        HashSet<Long> declaredSignatures = null;
        for (var call : calls.entrySet()) {
            int id = call.getKey();
            int kind = call.getValue();
            if (kind < 0 || id >= tables.methods.size()) {
                continue;
            }
            try {
                int entry = tables.methods.at(id);
                int ownerId = dex.getChar(entry);
                String type = tables.typeText(ownerId);
                String name = tables.memberText(dex.getInt(entry + 4), MAX_MEMBER_NAME);
                boolean constructor = name.equals("<init>") && kind == 0x70;
                if (type.startsWith("[")) {
                    var method = new DexCode.Method(type, name, tables.referenceDescriptor(dex.getChar(entry + 2)), -1);
                    require(DexTypedCall.arrayClone(method, kind));
                    references.put(id, method);
                    continue;
                }
                int current = dex.getInt(classEntry);
                // 只保留跨类静态访问器的原名, 后续仍须按真实声明核准分派和源码别名.
                boolean accessor = ownerId != current && kind == 0x71 && DexNestAccessor.matches(name);
                require(type.startsWith("L") && DexTypes.validType(type)
                        && (constructor || DexTypes.validName(name) || accessor));
                int flags = -1;
                if (ownerId == current) {
                    flags = declarations.getOrDefault(id, -1);
                    boolean isInterface = (dex.getInt(classEntry + 4) & AccessFlags.ACC_INTERFACE) != 0;
                    if (constructor) {
                        require(!isInterface && DexConstructorPairs.validFlags(flags));
                    } else if (flags == -1 && kind == 0x6e && !isInterface) {
                        // 仅本类 virtual 允许延后解析继承声明. 重复 method_id 不能绕过已有声明的分派检查.
                        if (declaredSignatures == null) {
                            declaredSignatures = new HashSet<>(declarations.size());
                            for (int declared : declarations.keySet()) {
                                declaredSignatures.add(methodSignatureId(tables.methods.at(declared)));
                            }
                        }
                        require(!declaredSignatures.contains(methodSignatureId(entry)));
                    } else {
                        require(validMethodFlags(flags) && kind == dispatch(flags, isInterface));
                    }
                } else {
                    // 重复的 type_id 不能把未声明的本类方法伪装成外部引用.
                    require(!tables.typeMatches(current, type));
                }
                String descriptor = tables.referenceDescriptor(dex.getChar(entry + 2),
                        constructor && ownerId != current);
                require(!constructor || descriptor.endsWith(")V"));
                references.put(id, new DexCode.Method(type.substring(1, type.length() - 1), name, descriptor, flags));
            } catch (IllegalArgumentException | BufferUnderflowException invalid) {
                // 不返回残缺引用, 由调用解码器拒绝缺少元数据的指令.
                continue;
            }
        }
        return references;
    }

    // 同一声明类中用 name_idx 和 proto_idx 区分重载, 不重复解析字符串和参数表.
    private long methodSignatureId(int entry) {
        return (long) dex.getInt(entry + 4) << 16 | dex.getChar(entry + 2);
    }

    // 仅跨过已知宽度的非调用指令. 只有全零才是 nop, 遇到载荷或未知指令停止扫描.
    private static int nonInvokeWidth(short word) {
        int op = word & 0xff;
        if (DexNumeric.width(op) != 0) {
            return DexNumeric.width(op);
        }
        if (DexArrayOp.width(op) != 0) {
            return DexArrayOp.width(op);
        }
        // 实例字段为 22c, 静态字段为 21c, 宽值也只占两个代码单元.
        if (op >= 0x52 && op <= 0x6d || DexCondition.supports(op) || DexFloatCompare.supports(op)) {
            return 2;
        }
        return switch (op) {
            case 0 -> word == 0 ? 1 : 0;
            case 7, 8, 9 -> op - 6; // move-object*
            case 0x0d, 0x1d, 0x1e, 0x27 -> 1; // move-exception, monitor-*, throw
            case 0x1a, 0x1c, 0x1f, 0x20, 0x22 -> 2; // const-string, const-class, check-cast, instance-of, new-instance
            case 0x0a, 0x0b, 0x0c, 0x0e, 0x0f, 0x10, 0x11 -> 1; // move-result*, return*
            case 0x28, 0x29, 0x2a -> op - 0x28 + 1; // goto*
            case 0x24, 0x25, 0x26, 0x2b, 0x2c -> 3; // filled-new-array*, fill-array-data, switch
            default -> Math.max(DexMemberDecoder.width(op),
                    Math.max(DexIntDecoder.width(op), DexWideDecoder.width(op)));
        };
    }
}
