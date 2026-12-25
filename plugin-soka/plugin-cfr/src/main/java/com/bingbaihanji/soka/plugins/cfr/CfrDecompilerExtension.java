package com.bingbaihanji.soka.plugins.cfr;

import com.bingbaihanji.soka.api.decompiler.Decompiler;
import com.bingbaihanji.soka.api.decompiler.DecompilerExtension;
import com.bingbaihanji.soka.api.decompiler.DecompilerParameter;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.sunsen.api.annotation.Extension;

import java.util.List;

@Extension(id = "soka.decompiler.cfr", order = 20, description = "CFR 反编译引擎")
public class CfrDecompilerExtension implements DecompilerExtension {

    @Override
    public DecompilerTypeEnum type() {
        return CfrDecompiler.TYPE;
    }


    @Override
    public Decompiler createDecompiler() {
        return new CfrDecompiler();
    }

    @Override
    public List<DecompilerParameter> parameters() {
        return CfrParameters.PARAMETERS;
    }
}
