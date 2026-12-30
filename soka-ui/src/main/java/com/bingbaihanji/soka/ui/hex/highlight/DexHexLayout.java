package com.bingbaihanji.soka.ui.hex.highlight;

import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.bingbaihanji.soka.service.android.DexDisassembly;
import com.bingbaihanji.soka.ui.hex.ByteArrayProvider;
import com.bingbaihanji.soka.ui.hex.HexViewController;
import com.bingbaihanji.soka.ui.hex.analyzer.Leb128;
import com.bingbaihanji.soka.ui.hex.model.PatternModel;
import com.googlecode.d2j.reader.Op;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/** 原始文件偏移与当前类指令序号的双向索引, 不为其他类展开指令 */
public final class DexHexLayout {
    private final ByteArrayProvider provider;
    private final PatternModel patterns = new PatternModel();
    private final ByteBuffer data;
    private final Map<String, List<Instruction>> methods = new HashMap<>();
    private final NavigableMap<Integer, Instruction> addresses = new TreeMap<>();
    private int definition = -1;
    private int classData = -1;
    private int type;

    /** 区间为左闭右开, pc 为方法内代码单元偏移, index 为 Smali 和 CFG 使用的序号 */
    public record Instruction(String method, int index, int pc, int start, int end) {
    }

    // 工作区提供的是只读输入, 不重复复制整份 DEX
    private DexHexLayout(ByteArrayProvider provider) {
        this.provider = provider;
        data = provider.buffer().order(ByteOrder.LITTLE_ENDIAN);
    }

    /** 独立验证方法签名及每条指令, 不可证明时保留字节浏览而不发布错误映射 */
    public static DexHexLayout load(DexDecompiler.Input input, String owner) throws IOException {
        byte[] bytes = input.source().read();
        var layout = new DexHexLayout(ByteArrayProvider.readOnlyDex(input.sha256(), bytes));
        if (DexHighlighter.describe(layout.data, layout.patterns)) {
            try {
                layout.index(owner, DexDisassembly.methods(bytes, owner));
            } catch (IOException | IllegalArgumentException | IndexOutOfBoundsException malformed) {
                // 放弃部分解析的类和指令标注, 仅保留已验证的文件结构.
                layout = new DexHexLayout(layout.provider);
                DexHighlighter.describe(layout.data, layout.patterns);
                org.slf4j.LoggerFactory.getLogger(DexHexLayout.class).debug("无法可靠定位 DEX 指令: {}", owner, malformed);
            }
        }
        return layout;
    }

    /** 获取完整 DEX 字节源 */
    public ByteArrayProvider provider() {
        return provider;
    }

    /** 返回当前类专属的结构索引 */
    public PatternModel patterns() {
        return patterns;
    }

    /** 类定义表位置, 缺失时为 -1 */
    public int definition() {
        return definition;
    }

    /** 类数据起点, 无数据时为 -1 */
    public int classData() {
        return classData;
    }

    /** 获取完整签名到已验证指令的索引 */
    public Map<String, List<Instruction>> methods() {
        return Collections.unmodifiableMap(methods);
    }

    /** 指令内部的操作数也归属该指令, 不映射填充或数据表 */
    public Instruction at(long address) {
        if (address < 0 || address >= data.limit()) {
            return null;
        }
        var entry = addresses.floorEntry((int) address);
        return entry != null && address < entry.getValue().end ? entry.getValue() : null;
    }

    // 通过类定义表的 type_idx 和完整描述符确定唯一目标类
    private void index(String owner, Map<String, MethodFlow> flows) throws IOException {
        String descriptor = "L" + owner + ";";
        for (int i = 0; i < data.getInt(96); i++) {
            int pos = table(96, i, 32);
            int id = data.getInt(pos);
            if (descriptor.equals(typeName(id))) {
                require(definition < 0);
                definition = pos;
                type = id;
            }
        }
        require(definition >= 0);
        region(definition, 32, "class_def_item", descriptor);
        String[] columns = {"class_idx", "access_flags", "superclass_idx", "interfaces_off", "source_file_idx",
                "annotations_off", "class_data_off", "static_values_off"};
        for (int i = 0; i < columns.length; i++) {
            int pos = definition + i * 4;
            region(pos, 4, columns[i], String.format("0x%08X", data.getInt(pos)));
        }
        int start = data.getInt(definition + 24);
        if (start == 0) {
            return;
        }
        int limit = sectionEnd(0x2000, start);
        data.position(start);
        int statics = uleb();
        int fields = uleb();
        int direct = uleb();
        int virtual = uleb();
        require((long) statics + fields <= data.getInt(80) && (long) direct + virtual <= data.getInt(88));
        readFields(statics);
        readFields(fields);
        readMethods(direct, flows);
        readMethods(virtual, flows);
        require(data.position() <= limit);
        classData = start;
        region(start, data.position() - start, "class_data_item", descriptor);
    }

    // 已校验的 map_list 中各段按偏移排列, 指令和类数据不得跨段.
    private int sectionEnd(int section, int offset) throws IOException {
        int map = data.getInt(52);
        int count = data.getInt(map);
        for (int i = 0; i < count; i++) {
            int pos = map + 4 + 12 * i;
            if (u2(pos) == section) {
                int end = i + 1 == count ? data.limit() : data.getInt(pos + 20);
                require(offset >= data.getInt(pos + 8) && offset < end);
                return end;
            }
        }
        throw new IOException("Missing DEX section");
    }

    // 静态字段和实例字段分别累加 field_idx_diff, 核对所属类后再标注名称和类型.
    private void readFields(int count) throws IOException {
        int id = 0;
        for (int i = 0; i < count; i++) {
            int start = data.position();
            int diff = uleb();
            require(i == 0 || diff != 0);
            id += diff;
            uleb();
            int field = table(80, id, 8);
            require(u2(field) == type);
            String name = string(data.getInt(field + 4));
            region(start, data.position() - start, "encoded_field", name + ":" + typeName(u2(field + 2)));
        }
    }

    // 两组方法各自从零开始累加 method_idx_diff
    private void readMethods(int count, Map<String, MethodFlow> flows) throws IOException {
        int id = 0;
        for (int i = 0; i < count; i++) {
            int start = data.position();
            int diff = uleb();
            require(i == 0 || diff != 0);
            id += diff;
            uleb();
            int code = uleb();
            String key = signature(id);
            var flow = flows.get(key);
            require(flow != null && (code != 0 || flow.instructions().isEmpty()));
            region(start, data.position() - start, "encoded_method", key + " @0x" + Integer.toHexString(code));
            if (code != 0 && !flow.instructions().isEmpty()) {
                readCode(code, key, flow);
            }
        }
    }

    // code_item 的头长 16 字节, insns_size 及指令偏移均以 16 位代码单元计
    private void readCode(int code, String key, MethodFlow flow) throws IOException {
        int limit = sectionEnd(0x2001, code);
        require(code % 4 == 0 && code <= limit - 16);
        int base = code + 16;
        int units = data.getInt(code + 12);
        require(units > 0 && units <= (limit - base) / 2);
        region(code, 16, "code_item", key + "  registers=" + u2(code) + "  insns_size=" + units);
        List<Instruction> verified = new ArrayList<>();
        int next = 0;
        for (var instruction : flow.instructions()) {
            int pc = instruction.dexOffset();
            if (pc < next || pc >= units) {
                return;
            }
            int address = base + pc * 2;
            int word = u2(address);
            Op op = Op.OPS[word & 255];
            if (op == null || op.format == null || !op.displayName.equals(instruction.opcode())
                    || (word != 0 && (word & 255) == 0) || op.format.size > units - pc) {
                return;
            }
            next = pc + op.format.size;
            verified.add(new Instruction(key, verified.size(), pc, address, base + next * 2));
        }
        require(methods.putIfAbsent(key, List.copyOf(verified)) == null);
        for (var insn : verified) {
            var before = addresses.floorEntry(insn.start);
            var after = addresses.ceilingKey(insn.start);
            require((before == null || before.getValue().end <= insn.start) && (after == null || after >= insn.end));
            addresses.put(insn.start, insn);
            String opcode = flow.instructions().get(insn.index).opcode();
            region(insn.start, insn.end - insn.start, opcode + " @+0x" + Integer.toHexString(insn.pc), key);
        }
    }

    // 按 method_id 和 proto_id 组成原始方法签名, 不用显示名猜重载
    private String signature(int id) throws IOException {
        int method = table(88, id, 8);
        require(u2(method) == type);
        int proto = table(72, u2(method + 2), 12);
        var result = new StringBuilder(string(data.getInt(method + 4))).append('(');
        int args = data.getInt(proto + 8);
        if (args != 0) {
            require(args >= data.getInt(108) && args <= data.limit() - 4);
            int count = data.getInt(args);
            require(count >= 0 && count <= 65535 && count <= (data.limit() - args - 4) / 2);
            for (int i = 0; i < count; i++) {
                result.append(typeName(u2(args + 4 + i * 2)));
                require(result.length() <= 65535);
            }
        }
        return result.append(')').append(typeName(data.getInt(proto + 4))).toString();
    }

    // 类型表指向字符串索引
    private String typeName(int index) throws IOException {
        return string(data.getInt(table(64, index, 4)));
    }

    // DEX 使用以零结尾的 Modified UTF-8, 长度前缀为 UTF-16 单元数
    private String string(int id) throws IOException {
        int offset = data.getInt(table(56, id, 4));
        require(offset >= data.getInt(108) && offset < data.limit());
        var cursor = data.duplicate().position(offset);
        long length = Leb128.read(cursor, false).orElseThrow(IOException::new);
        int start = cursor.position();
        int end = start;
        while (end < data.limit() && end - start <= 65535 && data.get(end) != 0) {
            end++;
        }
        int size = end - start;
        require(size <= 65535 && end < data.limit());
        byte[] encoded = new byte[size + 2];
        encoded[0] = (byte) (size >>> 8);
        encoded[1] = (byte) size;
        data.get(start, encoded, 2, size);
        try (var input = new DataInputStream(new ByteArrayInputStream(encoded))) {
            String value = input.readUTF();
            require(value.length() == length);
            return value;
        }
    }

    // 头部已经核对过表的范围
    private int table(int header, int index, int stride) throws IOException {
        require(index >= 0 && index < data.getInt(header));
        return data.getInt(header + 4) + index * stride;
    }

    // 读取可作文件偏移或索引的非负变长整数
    private int uleb() throws IOException {
        long value = Leb128.read(data, false).orElseThrow(IOException::new);
        require(value <= Integer.MAX_VALUE);
        return (int) value;
    }

    // 小端无符号短整数
    private int u2(int pos) {
        return Short.toUnsignedInt(data.getShort(pos));
    }

    // 类区域仅在该类的视图中叠加
    private void region(int start, int size, String name, String description) {
        patterns.addRegion(new PatternModel.Region(start, size, name, description,
                HexViewController.getInstance().getFieldColor(), null));
    }

    // 拒绝损坏的索引
    private static void require(boolean valid) throws IOException {
        if (!valid) {
            throw new IOException("Invalid DEX layout");
        }
    }
}
