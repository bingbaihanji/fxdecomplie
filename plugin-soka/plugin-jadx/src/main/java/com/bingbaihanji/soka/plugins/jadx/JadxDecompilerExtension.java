package com.bingbaihanji.soka.plugins.jadx;

import com.bingbaihanji.soka.api.decompiler.Decompiler;
import com.bingbaihanji.soka.api.decompiler.DecompilerExtension;
import com.bingbaihanji.soka.api.decompiler.DecompilerParameter;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.sunsen.api.annotation.Extension;

import java.util.List;

@Extension(id = "soka.decompiler.jadx", order = 40, description = "JADX 反编译引擎")
public class JadxDecompilerExtension implements DecompilerExtension {

    @Override
    public DecompilerTypeEnum type() {
        return JadxDecompiler.TYPE;
    }


    @Override
    public Decompiler createDecompiler() {
        return new JadxDecompiler();
    }

    @Override
    public List<DecompilerParameter> parameters() {
        return JadxParameters.PARAMETERS;
    }
}
