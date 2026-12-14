package bh.box.plugin.pyspider;

import android.content.Context;

import androidx.annotation.Keep;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.github.catvod.net.Net;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Util;

/**
 * Python Spider 加载器。
 *
 * 负责初始化 Chaquopy Python 运行时并创建 Spider 实例。
 * 走 Chaquopy 官方启动链路：Platform.getPath() 提取资产并返回 .imy 路径，
 * Platform.onStart() 调用 java.android.initialize，由 Python 侧注册
 * AssetFinder / sys.path / site / SSL CA（懒加载），与官方 AndroidPlatform 行为一致。
 *
 * 插件化适配（Platform 内处理）：
 * - Python 资产从插件 APK 预提取的 filesDir 加载，经快照 APK 注入 AssetManager；
 * - native 库位于插件 lib 目录，保留 loadNativeLibs / fixPythonapi / preload 链路。
 *
 * 调用链：PySpiderPlugin.getSpider() → Loader.spider() → init() → Platform
 */
public class Loader {

    /** Python app 模块引用，用于调用 spider() 工厂方法 */
    private PyObject app;

    /** 初始化 Python 运行时（如果尚未启动），并加载 app 模块 */
    private void init(Context context) {
        if (!Python.isStarted()) Python.start(new Platform(context));
        app = Python.getInstance().getModule("app");
    }

    /**
     * 创建 Spider 实例。
     * @param context 宿主上下文
     * @param api 爬虫源 API 地址
     * @param siteKey 站点唯一标识（Net 缓存隔离 / Local 命名空间 / 代理路由）
     */
    @Keep
    public Spider spider(Context context, String api, String siteKey) {
        api = Util.clanToAddress(api);
        if (app == null) init(context);
        // 远程源经宿主 Net 拉取（代理/DNS/UA/Cookie 统一走宿主网络栈，对齐 FM read_remote）
        Net net = new Net(null, siteKey);
        PyObject obj = null;
        try {
            obj = app.callAttr("spider", Path.py().getAbsolutePath(), api, siteKey, net);
            Spider spider = new Spider(app, obj, api, null, net);
            spider.siteKey = siteKey;
            return spider;
        } catch (RuntimeException | Error e) {
            if (obj == null) net.close();
            throw e;
        }
    }
}
