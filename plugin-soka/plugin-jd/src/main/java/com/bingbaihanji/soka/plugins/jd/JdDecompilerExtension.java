package com.bingbaihanji.soka.plugins.jd;

import com.bingbaihanji.soka.api.decompiler.Decompiler;
import com.bingbaihanji.soka.api.decompiler.DecompilerExtension;
import com.bingbaihanji.soka.api.decompiler.DecompilerParameter;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.sunsen.api.annotation.Extension;

import java.util.List;

@Extension(id = "soka.decompiler.jd", order = 50, description = "JD-Core 反编译引擎")
public class JdDecompilerExtension implements DecompilerExtension {

    /** Java 21 起交给兼容引擎处理 */
    @Override
    public int maxClassVersion() {
        return 64;
    }

    @Override
    public DecompilerTypeEnum type() {
        return JdDecompiler.TYPE;
    }


    @Override
    public Decompiler createDecompiler() {
        return new JdDecompiler();
    }

    @Override
    public List<DecompilerParameter> parameters() {
        return JdParameters.PARAMETERS;
    }
}
