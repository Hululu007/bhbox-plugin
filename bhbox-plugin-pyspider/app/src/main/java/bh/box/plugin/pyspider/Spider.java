package bh.box.plugin.pyspider;

import android.content.Context;

import com.chaquo.python.PyObject;
import com.github.catvod.net.Net;
import com.github.catvod.utils.Local;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.UriUtil;
import com.google.gson.Gson;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class Spider extends com.github.catvod.crawler.Spider {

    private final PyObject app;
    private final PyObject obj;
    private final String api;
    private final Gson gson;
    private final Net.Cookies cookies;
    /** 宿主能力桥：init 时创建并 bindNet 注入 Python，destroy 时级联关闭 */
    private final Streams streams = new Streams();
    private Net net;

    public Spider(PyObject app, PyObject obj, String api) {
        this(app, obj, api, null, null);
    }

    public Spider(PyObject app, PyObject obj, String api, Net.Cookies cookies, Net net) {
        this.gson = new Gson();
        this.app = app;
        this.obj = obj;
        this.api = api;
        this.cookies = cookies;
        this.net = net;
    }

    @Override
    public void init(Context context) {
        init(context,null);
    }

    @Override
    public void init(Context context, String extend) {
        // net 由 Loader 构造期传入（远程源拉取复用同一 Net）；兼容旧构造路径兜底新建
        if (net == null) net = new Net(cookies, siteKey);
        Local local = new Local(siteKey);
        try {
            obj.put("siteKey", siteKey);
            app.callAttr("bindNet", obj, new NetFacade(net), new UserAgent(), local, streams, null);
            PyObject dependence = app.callAttr("getDependence", obj);
            if (dependence != null) for (PyObject item : dependence.asList()) downloadPlugin(item + ".py");
            app.callAttr("init", obj, extend);
        } catch (RuntimeException | Error e) {
            closeResources(null);
            throw e;
        }
    }

    @Override
    public String homeContent(boolean filter) {
        return app.callAttr("homeContent", obj, filter).toString();
    }

    @Override
    public String homeVideoContent() {
        return app.callAttr("homeVideoContent", obj).toString();
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) {
        return app.callAttr("categoryContent", obj, tid, pg, filter, gson.toJson(extend)).toString();
    }

    @Override
    public String detailContent(List<String> ids) {
        return app.callAttr("detailContent", obj, gson.toJson(ids)).toString();
    }

    @Override
    public String searchContent(String key, boolean quick) {
        return app.callAttr("searchContent", obj, key, quick).toString();
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) {
        return app.callAttr("searchContent", obj, key, quick, pg).toString();
    }

    @Override
    public String searchContentPage(String key, boolean quick, String pg) {
        return app.callAttr("searchContentPage", obj, key, quick, pg).toString();
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) {
        return app.callAttr("playerContent", obj, flag, id, gson.toJson(vipFlags)).toString();
    }

    @Override
    public String liveContent(String url) {
        return app.callAttr("liveContent", obj, url).toString();
    }

    @Override
    public boolean manualVideoCheck() {
        return app.callAttr("manualVideoCheck", obj).toBoolean();
    }

    @Override
    public boolean isVideoFormat(String url) {
        return app.callAttr("isVideoFormat", obj, url).toBoolean();
    }

    @Override
    public Object[] proxyLocal(Map<String, String> params) {
        List<PyObject> list = app.callAttr("localProxy", obj, gson.toJson(params)).asList();
        if (list.size() < 3) throw new IllegalArgumentException("Proxy response requires status, MIME and body");
        boolean header = list.size() > 3 && list.get(3) != null;
        Object[] result = new Object[4];
        result[0] = list.get(0).toInt();
        result[1] = list.get(1).toString();
        result[2] = getStream(list.get(2));
        result[3] = header ? getHeader(list.get(3)) : null;
        return result;
    }

    @Override
    public String action(String action) {
        return app.callAttr("action", obj, action).toString();
    }

    @Override
    public String action(String action, String value) {
        return app.callAttr("action", obj, action, value).toString();
    }

    @Override
    public void destroy() {
        try {
            app.callAttr("destroy", obj);
        } catch (Exception ignored) {
        }
        closeResources(null);
    }

    /** 级联关闭 streams/net（对齐 FM closeResources 顺序），失败合并 suppressed。 */
    private void closeResources(Throwable failure) {
        try {
            streams.close();
        } catch (RuntimeException | Error error) {
            if (failure == null) failure = error;
            else if (error != failure) failure.addSuppressed(error);
        }
        try {
            if (net != null) net.close();
        } catch (RuntimeException | Error error) {
            if (failure == null) failure = error;
            else if (error != failure) failure.addSuppressed(error);
        }
    }

    private Map<String, String> getHeader(PyObject obj) {
        try {
            Map<String, String> header = new HashMap<>();
            for (Map.Entry<PyObject, PyObject> entry : obj.asMap().entrySet()) header.put(entry.getKey().toString(), entry.getValue().toString());
            return header;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * localProxy body 四形态：bytes/str 直接 ByteArrayInputStream；
     * 已包装的 ProxyBody（Python net.stream(gen)["stream"]）直接还原 InputStream；
     * 其余按 Python 可迭代对象处理（含生成器）→ streams.body() 流式回吐。
     */
    private InputStream getStream(PyObject o) {
        if (o == null) return null;
        if (o.type().toString().contains("bytes")) return new ByteArrayInputStream(o.toJava(byte[].class));
        if (o.type().toString().contains("str")) return new ByteArrayInputStream(o.toString().getBytes());
        try {
            return o.toJava(InputStream.class);
        } catch (Exception e) {
            return streams.body(o);
        }
    }

    private void downloadPlugin(String name) {
        String path = new File(Path.py().getAbsolutePath(), name).getAbsolutePath();
        String url = UriUtil.resolve(api, name);
        app.callAttr("downloadPlugin", path, url, name.replace("/", "."));
    }
}
