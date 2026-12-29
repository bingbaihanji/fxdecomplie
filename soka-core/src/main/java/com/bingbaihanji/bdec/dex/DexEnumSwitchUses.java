package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;
import static com.bingbaihanji.bdec.dex.DexTables.uleb;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 在完整 DEX 集内筛出合成映射数组的所有读者. 仅凭字段 final 无法证明数组元素不变. */
final class DexEnumSwitchUses {
    // 各文件共用一次扫描额度. 表项与指令单元分别限额, 命中方法还要通过原有 code_item 读取器.
    private int entries = 262_144;
    // 最多核查约 8 MiB 的实际指令区域.
    private int units = 4_194_304;
    // 限制需要按完整方法原型重读的使用点数.
    private static final int MAX_READERS = 16;
    // 只保留已限定到调用类的键, 不持有原始方法体.
    private final Set<String> readers = new HashSet<>();

    // 额度仅供一次字段核查使用.
    private DexEnumSwitchUses() {}

    // 同名字段在不同文件中可能具有不同的 field_id, 必须逐文件核查.
    static Set<String> readers(List<byte[]> files, String caller, DexCode.FieldRef field) {
        var scan = new DexEnumSwitchUses();
        try {
            for (var bytes : files) {
                require(!Thread.currentThread().isInterrupted());
                var dex = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
                scan.file(dex, new DexTables(dex), "L" + caller + ";", field);
            }
        } catch (BufferUnderflowException | IndexOutOfBoundsException invalid) {
            throw new IllegalArgumentException(invalid);
        }
        require(!scan.readers.isEmpty());
        return Set.copyOf(scan.readers);
    }

    // 先查字段符号, 无引用的文件只需排除映射类被继承后使用子类符号访问的情形.
    private void file(ByteBuffer dex, DexTables tables, String caller, DexCode.FieldRef field) {
        String holder = "L" + field.owner() + ";";
        charge(tables.fields.size(), tables.classes.size());
        int id = -1;
        for (int i = 0; i < tables.fields.size(); i++) {
            int at = tables.fields.at(i);
            if (tables.stringMatches(dex.getInt(at + 4), field.name()) && tables.typeMatches(dex.getChar(at), holder)
                    && tables.typeMatches(dex.getChar(at + 2), field.descriptor())) {
                require(id < 0 && i <= 0xffff);
                id = i;
            }
        }
        if (id >= 0) {
            rejectHandles(dex, tables, id);
        }
        for (int i = 0; i < tables.classes.size(); i++) {
            int at = tables.classes.at(i);
            int parent = dex.getInt(at + 8);
            require(parent == -1 || !tables.typeMatches(parent, holder));
            int data = dex.getInt(at + 24);
            // 映射类本身唯一的 <clinit> 已逐条核验, 其余类不能有任何额外写入.
            if (id >= 0 && data != 0 && !tables.typeMatches(dex.getInt(at), holder)) {
                methods(dex, tables, data, id, tables.typeMatches(dex.getInt(at), caller));
            }
        }
    }

    // 字段句柄可绕过 sget 导出数组. 检查 map_list 中每个 method_handle_item 的实际目标.
    private void rejectHandles(ByteBuffer dex, DexTables tables, int id) {
        int map = dex.getInt(52);
        tables.checkData(map, 4);
        int count = dex.getInt(map);
        require(count > 0 && count <= 256);
        tables.checkData(map + 4, count * 12);
        for (int i = 0; i < count; i++) {
            int at = map + 4 + i * 12;
            if (dex.getChar(at) != 0x0008) {
                continue;
            }
            int size = dex.getInt(at + 4);
            int offset = dex.getInt(at + 8);
            charge(size, 0);
            require(offset >= DexTables.HEADER_SIZE && offset <= dex.limit() - size * 8);
            for (int j = 0; j < size; j++) {
                int handle = offset + j * 8;
                require(dex.getChar(handle) > 3 || dex.getChar(handle + 4) != id);
            }
        }
    }

    // 仅遍历 class_data 索引, 不为无关类构造元数据或读取签名和方法体.
    private void methods(ByteBuffer dex, DexTables tables, int data, int id, boolean caller) {
        tables.checkData(data, 4);
        var cursor = dex.duplicate().position(data);
        int fields = charge(uleb(cursor), uleb(cursor));
        int direct = uleb(cursor);
        int methods = charge(direct, uleb(cursor));
        for (int i = 0; i < fields; i++) {
            uleb(cursor);
            uleb(cursor);
        }
        int index = 0;
        for (int i = 0; i < methods; i++) {
            index = tables.methods.nextIndex(cursor, index, i == 0 || i == direct);
            uleb(cursor);
            int code = uleb(cursor);
            if (code != 0 && references(dex, tables, code, id)) {
                require(caller && readers.size() < MAX_READERS);
                int at = tables.methods.at(index);
                String name = tables.memberText(dex.getInt(at + 4), DexTables.MAX_MEMBER_NAME);
                String descriptor = tables.referenceDescriptor(dex.getChar(at + 2));
                require(DexTypes.validName(name) && readers.add(name + descriptor));
            }
        }
    }

    // 按每个代码单元保守筛查 21c, 不依赖部分解码器能跳过未知指令. 数据碰巧匹配时也拒绝.
    private boolean references(ByteBuffer dex, DexTables tables, int code, int id) {
        tables.checkData(code, 16);
        int count = dex.getInt(code + 12);
        require(count > 0 && count <= units && code % 4 == 0);
        units -= count;
        tables.checkData(code + 16, count * 2);
        boolean found = false;
        for (int pc = 0; pc + 1 < count; pc++) {
            int at = code + 16 + pc * 2;
            int op = Byte.toUnsignedInt(dex.get(at));
            if (op >= 0x60 && op <= 0x6d && dex.getChar(at + 2) == id) {
                require(pc == 0 && op == 0x62);
                found = true;
            }
        }
        return found;
    }

    // 先扣除预算再计算总项数, 避免不可信计数相加溢出.
    private int charge(int first, int second) {
        require(!Thread.currentThread().isInterrupted() && first >= 0 && first <= entries
                && second >= 0 && second <= entries - first);
        entries -= first + second;
        return first + second;
    }
}
