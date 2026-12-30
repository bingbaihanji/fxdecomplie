package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.api.android.AndroidResources;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.sunsen.api.annotation.ExtensionPoint;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** APK 资源扩展点. 插件只能通过当前工作区访问其资源及指令. */
@ExtensionPoint(id = "soka.android.resources", description = "解析安卓资源表和二进制 XML")
public interface AndroidResourceProvider extends AndroidResources {
    /** 每个工作区单独打开资源表. */
    Session open(byte[] arsc) throws IOException;

    /** 与当前工作区一同释放的资源查询会话. */
    interface Session extends Table {
        /** 在首个用法请求时构建引用索引. */
        List<Usage> usages(Workspace workspace, int id) throws IOException;

        /** 导出选定资源, 不改写 APK. */
        void export(Workspace workspace, List<Entry> entries, List<Usage> usages, Path destination) throws IOException;
    }
}
