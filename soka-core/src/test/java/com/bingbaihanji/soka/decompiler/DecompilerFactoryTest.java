package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.soka.api.decompiler.Decompiler;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DecompilerFactoryTest {

    private static final DecompilerTypeEnum JADX =
            DecompilerTypeEnum.of("JADX", "1.5.6");


    @AfterEach
    void cleanup() {
        DecompilerFactory.cleanup();
    }

    @Test
    void returnsSameInstanceForSameType() {
        Decompiler d1 = DecompilerFactory.getDecompiler(DecompilerTypeEnum.BDEC);
        Decompiler d2 = DecompilerFactory.getDecompiler(DecompilerTypeEnum.BDEC);
        assertSame(d1, d2);
    }

    @Test
    void bdecIsAlwaysAvailableWithPluginsDisabled() {
        assertTrue(DecompilerFactory.isAvailable(DecompilerTypeEnum.BDEC));
        assertEquals(DecompilerTypeEnum.BDEC,
                DecompilerFactory.resolveAvailable(JADX));
        assertFalse(DecompilerFactory.isAvailable(JADX));
        assertTrue(DecompilerFactory.availableTypes().contains(DecompilerTypeEnum.BDEC));
    }

    @Test
    void unavailablePluginEngineFailsClearly() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> DecompilerFactory.getDecompiler(JADX));
        assertTrue(ex.getMessage().contains("插件未加载"));
    }

    @Test
    void cleanupDoesNotThrow() {
        DecompilerFactory.getDecompiler(DecompilerTypeEnum.BDEC);
        assertDoesNotThrow(DecompilerFactory::cleanup);
    }
}
