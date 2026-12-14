package bh.box.plugin.pyspider;

import androidx.annotation.Keep;

import com.github.catvod.net.Net;
import com.github.catvod.net.NetOptions;
import com.github.catvod.net.NetSocket;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * 宿主 Net 的插件侧门面（Python NetAdapter 的 native 对象）。
 *
 * BHBox catvod Net 相比 FM 缺少 reqParts/wsParts/jsonText/cached(Callable)/refresh，
 * 本类在插件内组合 Net 现有 API 补齐，返回协议与 FM 一致：
 * - reqParts/wsParts → Object[]{metadataJson, content}
 * - jsonText → 文本（非 2xx 或 error 抛 IllegalStateException）
 * - cached → 阻塞取缓存，loader 在独立线程执行（Python Callable dynamic_proxy）
 * - refresh → 后台刷新（stale=false），失败仅记日志
 * batch/map 的并发由 Python 侧线程池驱动，不经本类。
 *
 * socketAsync/cachedAsync/requestStreamAsync 返回宿主混淆后的 java9
 * CompletableFuture，一律经 NetAsync 反射调用并按系统 Future 接收。
 */
@Keep
public final class NetFacade {

    private final Net net;

    public NetFacade(Net net) {
        this.net = net;
    }

    /** 包内访问器：Streams/NetAsync 反射桥需要原生 Net */
    Net net() {
        return net;
    }

    public Object[] reqParts(String url, String json) {
        return parts(url, json, false);
    }

    public Object[] wsParts(String url, String json) {
        return parts(url, json, true);
    }

    private Object[] parts(String url, String json, boolean webSocket) {
        NetOptions options = new NetOptions();
        try {
            options = NetOptions.from(json);
            Net.Result result = webSocket ? socket(url, options) : net.request(url, options);
            return result.parts(options);
        } catch (Exception e) {
            return Net.Result.failure(e).parts(options);
        }
    }

    private Net.Result socket(String url, NetOptions options) throws IOException {
        Future<?> future;
        try {
            future = NetAsync.socket(net, url, options);
        } catch (Exception e) {
            return Net.Result.failure(e.getCause() != null ? e.getCause() : e);
        }
        try {
            return (Net.Result) future.get();
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return Net.Result.failure(interrupted(e));
        } catch (ExecutionException e) {
            return Net.Result.failure(e.getCause());
        }
    }

    private static InterruptedIOException interrupted(InterruptedException cause) {
        Thread.currentThread().interrupt();
        InterruptedIOException error = new InterruptedIOException("Thread interrupted");
        error.initCause(cause);
        return error;
    }

    public String jsonText(String url, String options) {
        NetOptions request = NetOptions.from(options);
        if (request.getBuffer() != 0) throw new IllegalArgumentException("JSON requests require text content");
        Net.Result result = net.request(url, request);
        if (result.error != null) throw new IllegalStateException(result.error);
        int code = (Integer) result.code;
        if (code < 200 || code >= 300) throw new IllegalStateException("HTTP " + code);
        // text 私有：经 parts 组合取回文本（buffer=0 → content 为字符串）
        Object content = result.parts(request)[1];
        return content instanceof String text ? text : "";
    }

    public String cached(String key, String options, Callable<String> loader) throws Exception {
        if (loader == null) throw new IllegalArgumentException("Cache loader is required");
        Future<?> result = NetAsync.cached(net, key, options, loader);
        try {
            return (String) result.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw interrupted(e);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof Exception failure) throw failure;
            if (cause instanceof Error failure) throw failure;
            throw new IllegalStateException(cause);
        }
    }

    public void refresh(String key, String options, Callable<String> loader) {
        if (loader == null) throw new IllegalArgumentException("Cache loader is required");
        // stale=false：刷新仅更新缓存，不返回旧值；ttl/persist 经 Gson 提取（兼容 Python json.dumps 的空格）
        NetAsync.refresh(net, key, "{\"ttl\":" + longField(options, "ttl") + ",\"stale\":false,\"persist\":" + boolField(options, "persist") + "}", loader);
    }

    private static long longField(String options, String name) {
        com.google.gson.JsonObject obj = com.github.catvod.utils.Json.parse(options).getAsJsonObject();
        if (obj == null || !obj.has(name) || !obj.get(name).isJsonPrimitive()) throw new IllegalArgumentException("Cache " + name + " requires integer milliseconds");
        try {
            return obj.get(name).getAsLong();
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Cache " + name + " requires integer milliseconds");
        }
    }

    private static boolean boolField(String options, String name) {
        com.google.gson.JsonObject obj = com.github.catvod.utils.Json.parse(options).getAsJsonObject();
        return obj != null && obj.has(name) && obj.get(name).isJsonPrimitive() && obj.get(name).getAsBoolean();
    }

    public void download(String url, String json, File file) throws IOException {
        net.download(url, json, file);
    }

    /** 返回包装门面（协议同 self），Python 侧 session() 后仍能调 reqParts 等桥接方法 */
    public NetFacade session() {
        return new NetFacade(net.session());
    }

    public String getCookie(String url) {
        return net.getCookie(url);
    }

    public boolean setCookie(String url, String cookie) {
        return net.setCookie(url, cookie);
    }

    public String peek(String key) {
        return net.peek(key);
    }

    public void clearCache(String key) {
        net.clearCache(key);
    }

    public void sleep(long ms) throws InterruptedIOException {
        net.sleep(ms);
    }

    public NetSocket connect(String url, String json, NetSocket.Listener listener) throws IOException {
        return net.connect(url, json, listener);
    }

    public void close() {
        net.close();
    }
}
