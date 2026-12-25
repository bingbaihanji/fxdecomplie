package com.bingbaihanji.soka.plugins.procyon;

import com.bingbaihanji.soka.api.decompiler.Decompiler;
import com.bingbaihanji.soka.api.decompiler.DecompilerExtension;
import com.bingbaihanji.soka.api.decompiler.DecompilerParameter;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.sunsen.api.annotation.Extension;

import java.util.List;

@Extension(id = "soka.decompiler.procyon", order = 30, description = "Procyon 反编译引擎")
public class ProcyonDecompilerExtension implements DecompilerExtension {

    @Override
    public DecompilerTypeEnum type() {
        return ProcyonDecompiler.TYPE;
    }


    @Override
    public Decompiler createDecompiler() {
        return new ProcyonDecompiler();
    }

    @Override
    public List<DecompilerParameter> parameters() {
        return ProcyonParameters.PARAMETERS;
    }
}
