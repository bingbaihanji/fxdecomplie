package com.bingbaihanji.soka.ui;

import com.bingbaihanji.soka.constants.BootstrapPaths;

/**
 * Soka 应用启动器,委托到 {@link SokaApplication#main(String[])}.
 */
public final class SokaLauncher {

    private SokaLauncher() {
    }

    /**
     * 程序入口,先收拢运行期目录再委托到 SokaApplication.main()
     */
    public static void main(String[] args) {
        BootstrapPaths.configure();
        SokaApplication.main(args);
    }
}
