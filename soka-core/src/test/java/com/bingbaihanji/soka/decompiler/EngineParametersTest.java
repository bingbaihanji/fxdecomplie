package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EngineParametersTest {

    private static final DecompilerTypeEnum JD =
            DecompilerTypeEnum.of("JD", "1.1.3");


    @Test
    void forTypeReturnsPerEngineList() {
        assertSame(BdecParameters.PARAMETERS, EngineParameters.forType(DecompilerTypeEnum.BDEC));
    }

    @Test
    void forTypeNeverNullForAnyEnum() {
        for (DecompilerTypeEnum type : new DecompilerTypeEnum[]{DecompilerTypeEnum.BDEC, JD}) {
            assertNotNull(EngineParameters.forType(type), "forType 不应返回 null: " + type);
        }
    }

    @Test
    void pluginEngineWithoutLoadedPluginReturnsEmptyList() {
        assertTrue(EngineParameters.forType(JD).isEmpty());
    }
}
