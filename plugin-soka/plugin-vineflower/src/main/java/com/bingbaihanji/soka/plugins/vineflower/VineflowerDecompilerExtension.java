package com.bingbaihanji.soka.plugins.vineflower;

import com.bingbaihanji.soka.api.decompiler.Decompiler;
import com.bingbaihanji.soka.api.decompiler.DecompilerExtension;
import com.bingbaihanji.soka.api.decompiler.DecompilerParameter;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.sunsen.api.annotation.Extension;

import java.util.List;

@Extension(id = "soka.decompiler.vineflower", order = 10, description = "Vineflower 反编译引擎")
public class VineflowerDecompilerExtension implements DecompilerExtension {

    @Override
    public DecompilerTypeEnum type() {
        return VineflowerDecompiler.TYPE;
    }


    @Override
    public Decompiler createDecompiler() {
        return new VineflowerDecompiler();
    }

    @Override
    public List<DecompilerParameter> parameters() {
        return VineflowerParameters.PARAMETERS;
    }
}
