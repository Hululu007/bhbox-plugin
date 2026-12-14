package com.github.tvbox.quickjs.method;

import com.github.catvod.Init;
import com.github.catvod.Runtime;
import com.github.catvod.net.Net;
import com.github.catvod.net.NetOptions;
import com.github.catvod.net.NetSocket;
import com.github.catvod.utils.Crypto;
import com.github.catvod.utils.Json;
import com.github.catvod.utils.Local;
import com.github.catvod.utils.UriUtil;
import com.github.tvbox.quickjs.utils.HtmlQuery;
import com.github.tvbox.quickjs.utils.Trans;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.whl.quickjs.wrapper.JSCallFunction;
import com.whl.quickjs.wrapper.JSFunction;
import com.whl.quickjs.wrapper.JSObject;
import com.whl.quickjs.wrapper.QuickJSContext;

import java.io.File;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import java9.util.concurrent.CompletableFuture;

/**
 * FM qjs（net.js/dialog.js/catvod.js）的宿主桥：以 globalThis.__catvod_host__ 暴露给 JS。
 * 宿主能力经 Runtime 注入点消费（cookie/UA/dialog/openWeb）；未注入时全部走安全默认值。
 * net.js 内所有 host 调用均位于 async 包装中，宿主方法同步阻塞返回即可；
 * 需要回到 JS 的回调（cached loader/complete、download、socket 事件）统一 submit 到
 * 引擎所属的单线程 executor（即 JS 线程）执行。
 */
public class HostBridge {

    private static final Gson GSON = new Gson();

    private final QuickJSContext ctx;
    private final ExecutorService executor;
    private final String siteKey;
    private final Net.Cookies cookies;
    private final Net net;
    private final Local local;
    private final AtomicInteger nextSession = new AtomicInteger();
    private final AtomicInteger nextLoad = new AtomicInteger();
    private final AtomicInteger nextSocket = new AtomicInteger();
    private final AtomicInteger nextStream = new AtomicInteger();
    private final Map<Integer, Net> sessions = new ConcurrentHashMap<>();
    private final Map<Integer, CompletableFuture<String>> loads = new ConcurrentHashMap<>();
    private final Map<String, Net.StreamResult> streams = new ConcurrentHashMap<>();
    private final Map<String, StreamBodyResult> bodies = new ConcurrentHashMap<>();
    private final Map<Integer, SocketConn> sockets = new ConcurrentHashMap<>();
    private final Set<JSFunction> pendingDialogs = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private volatile JSObject dialogActionsObj;

    public static HostBridge register(QuickJSContext ctx, ExecutorService executor, String siteKey) {
        HostBridge bridge = new HostBridge(ctx, executor, siteKey);
        bridge.bind();
        return bridge;
    }

    private HostBridge(QuickJSContext ctx, ExecutorService executor, String siteKey) {
        this.ctx = ctx;
        this.executor = executor;
        this.siteKey = siteKey == null ? "" : siteKey;
        // cookie 经 Runtime 注入的 WebView CookieManager 提供（未注入时空 cookie 提供者）
        this.cookies = new Net.Cookies() {
            @Override
            public String getCookie(String url) {
                Net.Cookies provider = Runtime.cookies();
                return provider == null ? "" : provider.getCookie(url);
            }

            @Override
            public boolean setCookie(String url, String value) {
                Net.Cookies provider = Runtime.cookies();
                return provider != null && provider.setCookie(url, value);
            }
        };
        this.net = new Net(this.cookies, this.siteKey);
        this.local = new Local(this.siteKey);
    }

    private void bind() {
        JSObject host = ctx.createJSObject();
        set(host, "siteKey", siteKey);
        setFn(host, "req", this::req);
        setFn(host, "ws", this::ws);
        setFn(host, "getUserAgent", args -> Runtime.userAgent());
        setFn(host, "getCookie", args -> cookies.getCookie(str(args, 0)));
        setFn(host, "setCookie", args -> cookies.setCookie(str(args, 0), str(args, 1)));
        setFn(host, "session", args -> openSession());
        setFn(host, "closeSession", args -> closeSession(intArg(args, 0)));
        setFn(host, "sleep", this::sleep);
        setFn(host, "download", this::download);
        setFn(host, "stream", this::stream);
        setFn(host, "openStream", this::stream);
        setFn(host, "streamRead", this::streamRead);
        setFn(host, "streamClose", this::streamClose);
        setFn(host, "streamBody", this::streamBody);
        setFn(host, "connect", this::connect);
        setFn(host, "socketSend", this::socketSend);
        setFn(host, "socketClose", args -> closeSocket(intArg(args, 0), bool(args, 1)));
        setFn(host, "cached", this::cached);
        setFn(host, "cacheResolve", this::cacheResolve);
        setFn(host, "peek", this::peek);
        setFn(host, "clearCache", this::clearCache);
        setFn(host, "local", this::local);
        setFn(host, "proxyUrl", this::proxyUrl);
        setFn(host, "dialog", this::dialog);
        setFn(host, "openWeb", this::openWeb);
        setFn(host, "dialogActions", args -> {
            Object value = arg(args, 0);
            if (value instanceof JSObject object) {
                object.hold();
                dialogActionsObj = object;
            }
            return null;
        });
        setFn(host, "danmakuUrl", args -> "");
        // 宿主未注册实时弹幕桥（Runtime 已精简，无 emitDanmaku）：保留绑定防蜘蛛脚本调用抛 TypeError
        setFn(host, "emitDanmaku", args -> Boolean.FALSE);
        setFn(host, "attach", args -> null);
        setFn(host, "eval", this::eval);
        setFn(host, "s2t", args -> Trans.s2t(false, str(args, 0)));
        setFn(host, "t2s", args -> Trans.t2s(false, str(args, 0)));
        setFn(host, "joinUrl", args -> UriUtil.resolve(str(args, 0), str(args, 1)));
        setFn(host, "htmlQuery", args -> ctx.parse(HtmlQuery.query(str(args, 0), str(args, 1))));
        setFn(host, "md5X", args -> Crypto.md5(str(args, 0)));
        setFn(host, "sha256X", args -> Crypto.sha256(str(args, 0)));
        setFn(host, "randomX", args -> Crypto.randomUrlSafe(intArg(args, 0, 0)));
        setFn(host, "aesX", this::aesX);
        setFn(host, "desX", this::desX);
        setFn(host, "rsaX", this::rsaX);
        ctx.getGlobalObject().set("__catvod_host__", host);
        host.hold();
        host.release();
    }

    private static void setFn(JSObject target, String name, JSCall handler) {
        target.set(name, (com.whl.quickjs.wrapper.JSCallFunction) args -> {
            try {
                return handler.apply(args);
            } catch (RuntimeException error) {
                throw error;
            } catch (Exception error) {
                throw new RuntimeException(message(error), error);
            }
        });
    }

    private static void set(JSObject target, String name, Object value) {
        // 仅使用 wrapper 的强类型 set 重载；setObject 对基本类型会触发 JNI 检查崩溃
        if (value == null) return;
        if (value instanceof JSObject o) target.set(name, o);
        else if (value instanceof byte[] b) target.set(name, b);
        else if (value instanceof String s) target.set(name, s);
        else if (value instanceof Integer i) target.set(name, i);
        else if (value instanceof Long l) target.set(name, l.doubleValue());
        else if (value instanceof Double d) target.set(name, d);
        else if (value instanceof Boolean b) target.set(name, b);
        else target.set(name, String.valueOf(value));
    }

    private interface JSCall {
        Object apply(Object[] args) throws Exception;
    }

    private static Object[] normalize(Object[] args) {
        return args == null ? new Object[0] : args;
    }

    private static Object arg(Object[] args, int index) {
        return args == null || index >= args.length ? null : args[index];
    }

    private static String str(Object[] args, int index) {
        Object value = arg(args, index);
        if (value == null) return null;
        // JSObject/JSArray 必须经 stringify 序列化，toString() 非 JSON 文本
        if (value instanceof JSObject object) return object.stringify();
        return value.toString();
    }

    private static Integer intArg(Object[] args, int index) {
        Number value = (Number) arg(args, index);
        return value == null ? null : value.intValue();
    }

    private static int intArg(Object[] args, int index, int fallback) {
        Number value = (Number) arg(args, index);
        return value == null ? fallback : value.intValue();
    }

    private static Boolean bool(Object[] args, int index) {
        Object value = arg(args, index);
        return value instanceof Boolean b ? b : value != null && Boolean.parseBoolean(value.toString());
    }

    private static String message(Throwable error) {
        while (error.getCause() != null && error.getCause() != error) error = error.getCause();
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    private void submit(Runnable runnable) {
        if (!executor.isShutdown()) executor.submit(runnable);
    }

    private JsonObject json(JSObject options) {
        if (options == null) return new JsonObject();
        return Json.strict(options.stringify()).getAsJsonObject();
    }

    private Net client(JsonObject json) {
        JsonElement value = json.get("netId");
        if (value == null || value.isJsonNull()) return net;
        Net session = sessions.get(value.getAsInt());
        if (session == null) throw new IllegalStateException("Network session is unavailable");
        return session;
    }

    private Net client(JSObject options) {
        return client(json(options));
    }

    private Net client(Integer id) {
        if (id == null) return net;
        Net session = sessions.get(id);
        if (session == null) throw new IllegalStateException("Network session is unavailable");
        return session;
    }

    private JSObject toJsResult(NetOptions options, Net.Result result) {
        Object[] parts = result.parts(options);
        JSObject object = (JSObject) ctx.parse((String) parts[0]);
        Object body = parts[1];
        if (body instanceof String s) object.set("content", s);
        else if (body instanceof byte[] b) object.set("content", b);
        else object.set("content", "");
        return object;
    }

    private Object req(Object[] args) {
        try {
            JSObject options = (JSObject) arg(args, 1);
            NetOptions request = NetOptions.from(options == null ? "{}" : options.stringify());
            Net.Result result = client(options).request(str(args, 0), request);
            return toJsResult(request, result);
        } catch (Exception error) {
            return toJsResult(new NetOptions(), Net.Result.failure(error));
        }
    }

    private Object ws(Object[] args) {
        try {
            JSObject options = (JSObject) arg(args, 1);
            NetOptions request = NetOptions.from(options == null ? "{}" : options.stringify());
            Net.Result result = client(options).socketAsync(str(args, 0), request).get();
            return toJsResult(request, result);
        } catch (Exception error) {
            return toJsResult(new NetOptions(), Net.Result.failure(error));
        }
    }

    private Object sleep(Object[] args) {
        try {
            client(intArg(args, 1)).sleep((long) ((Number) arg(args, 0)).doubleValue());
        } catch (java.io.InterruptedIOException error) {
            throw new RuntimeException(message(error));
        }
        return null;
    }

    private Object openSession() {
        Net session = net.session();
        int id = nextSession.incrementAndGet();
        sessions.put(id, session);
        return id;
    }

    private Object closeSession(Integer id) {
        Net session = sessions.remove(id);
        if (session == null) throw new IllegalStateException("Network session is unavailable");
        session.close();
        return Boolean.TRUE;
    }

    private Object download(Object[] args) {
        JSObject options = (JSObject) arg(args, 2);
        JSFunction complete = (JSFunction) arg(args, 3);
        String url = str(args, 0);
        String path = str(args, 1);
        String settings = options == null ? "{}" : options.stringify();
        Net client = client(options);
        if (complete != null) complete.hold();
        submit(() -> {
            Throwable failure = null;
            try {
                client.download(url, settings, new File(path));
            } catch (Throwable error) {
                failure = error;
            }
            String error = failure == null ? null : message(failure);
            if (complete != null) submit(() -> {
                try {
                    complete.call(error);
                } finally {
                    complete.release();
                }
            });
        });
        return null;
    }

    private JSObject streamInfo(String token, Net.StreamResult result) {
        JSObject object = ctx.createJSObject();
        set(object, "token", token);
        set(object, "code", result.code);
        set(object, "contentType", result.contentType);
        JSObject headers = ctx.createJSObject();
        for (Map.Entry<String, Object> entry : result.headers.entrySet()) set(headers, entry.getKey(), entry.getValue());
        object.set("headers", headers);
        return object;
    }

    private JSObject streamError(Throwable error) {
        JSObject object = ctx.createJSObject();
        object.set("error", message(error));
        return object;
    }

    private Object stream(Object[] args) {
        try {
            JSObject options = (JSObject) arg(args, 1);
            JsonObject settings = json(options);
            NetOptions request = GSON.fromJson(settings, NetOptions.class);
            Net.StreamResult result = client(settings).requestStreamAsync(str(args, 0), request).get();
            String token = nextStream.incrementAndGet() + ":stream";
            streams.put(token, result);
            return streamInfo(token, result);
        } catch (Exception error) {
            return streamError(error);
        }
    }

    private Object streamRead(Object[] args) {
        String token = str(args, 0);
        Net.StreamResult stream = streams.get(token);
        if (stream == null) throw new IllegalStateException("Stream reader is closed");
        try {
            int size = intArg(args, 1, 65536);
            ByteBuffer bytes = ByteBuffer.allocate(size);
            Integer count = stream.readAsync(bytes).get();
            if (count == null || count == -1) {
                release(token);
                return null;
            }
            bytes.flip();
            byte[] chunk = new byte[count];
            bytes.get(chunk);
            return chunk;
        } catch (Exception error) {
            release(token);
            throw new RuntimeException(message(error));
        }
    }

    private void release(String token) {
        Net.StreamResult stream = streams.remove(token);
        if (stream != null) stream.close();
    }

    private Object streamClose(Object[] args) {
        String token = str(args, 0);
        Net.StreamResult stream = streams.remove(token);
        if (stream != null) {
            stream.close();
            return Boolean.TRUE;
        }
        StreamBodyResult body = bodies.remove(token);
        if (body != null) {
            body.shutdown();
            return Boolean.TRUE;
        }
        return Boolean.FALSE;
    }

    private Object connect(Object[] args) {
        JSObject options = (JSObject) arg(args, 1);
        JSFunction callback = (JSFunction) arg(args, 2);
        if (callback == null) throw new IllegalArgumentException("WebSocket requires a callback");
        callback.hold();
        JsonObject settings = json(options);
        try {
            NetOptions request = GSON.fromJson(settings, NetOptions.class);
            int id = nextSocket.incrementAndGet();
            SocketConn conn = new SocketConn(callback);
            sockets.put(id, conn);
            conn.socket = client(settings).connect(str(args, 0), settings.toString(), (socket, event) -> submit(() -> dispatch(id, event)));
            return id;
        } catch (Exception error) {
            callback.release();
            throw new RuntimeException(message(error));
        }
    }

    private void dispatch(int id, NetSocket.Event event) {
        SocketConn conn = sockets.get(id);
        if (conn == null) return;
        Object[] parts = event.parts();
        JSObject payload = (JSObject) ctx.parse((String) parts[0]);
        Object content = parts[1];
        if (content instanceof String s) payload.set("content", s);
        else if (content instanceof byte[] b) payload.set("content", b);
        try {
            conn.callback.call(payload);
        } catch (Throwable error) {
            com.github.catvod.utils.LOG.e("socket callback error: " + message(error));
            NetSocket socket = conn.socket;
            if (socket != null) socket.cancel();
        }
        if ("close".equals(event.type)) {
            sockets.remove(id);
            conn.release();
        }
    }

    private Object socketSend(Object[] args) {
        SocketConn conn = sockets.get(intArg(args, 0));
        if (conn == null || conn.socket == null) return Boolean.FALSE;
        Object text = arg(args, 1);
        Object bytes = arg(args, 2);
        if (text != null) return conn.socket.send(text.toString());
        return bytes instanceof byte[] data ? conn.socket.send(data) : Boolean.FALSE;
    }

    private Object closeSocket(Integer id, Boolean cancel) {
        SocketConn conn = sockets.get(id);
        if (conn == null) return null;
        NetSocket socket = conn.socket;
        if (socket == null) {
            sockets.remove(id);
            conn.release();
        } else if (Boolean.TRUE.equals(cancel)) {
            sockets.remove(id);
            conn.release();
            socket.cancel();
        } else {
            socket.close();
        }
        return null;
    }

    private Object cached(Object[] args) {
        JSFunction loader = (JSFunction) arg(args, 3);
        JSFunction complete = (JSFunction) arg(args, 4);
        if (loader == null || complete == null) return Boolean.FALSE;
        loader.hold();
        complete.hold();
        AtomicBoolean loaderReleased = new AtomicBoolean();
        Runnable releaseLoader = () -> {
            if (loaderReleased.compareAndSet(false, true)) loader.release();
        };
        try {
            String key = str(args, 0);
            String settings = str(args, 1) == null ? "{}" : str(args, 1);
            Net client = client(intArg(args, 2));
            CompletableFuture<String> result = client.cachedAsync(key, settings, () -> {
                int ticket = nextLoad.incrementAndGet();
                CompletableFuture<String> load = new CompletableFuture<>();
                loads.put(ticket, load);
                submit(() -> {
                    try {
                        loader.call(ticket);
                    } catch (Throwable error) {
                        loads.remove(ticket);
                        load.completeExceptionally(error);
                    } finally {
                        releaseLoader.run();
                    }
                });
                return load;
            });
            result.whenComplete((value, error) -> submit(() -> deliver(complete, value, error)));
        } catch (Exception error) {
            releaseLoader.run();
            submit(() -> deliver(complete, null, error));
        }
        return Boolean.TRUE;
    }

    private void deliver(JSFunction complete, String json, Throwable error) {
        try {
            if (error == null) complete.call(json, null, null);
            else complete.call(null, message(error), null);
        } finally {
            complete.release();
        }
    }

    private Object cacheResolve(Object[] args) {
        Integer ticket = intArg(args, 0);
        Object reason = arg(args, 2);
        CompletableFuture<String> load = ticket == null ? null : loads.remove(ticket);
        if (load == null) return Boolean.FALSE;
        if (reason != null) return load.completeExceptionally(new RuntimeException(reason.toString()));
        String json = str(args, 1);
        return load.complete(json == null ? "null" : json);
    }

    private Object peek(Object[] args) {
        try {
            String value = client(intArg(args, 1)).peek(str(args, 0));
            return value == null ? "{\"found\":false}" : "{\"found\":true,\"value\":" + value + "}";
        } catch (Exception error) {
            JsonObject result = new JsonObject();
            result.addProperty("error", message(error));
            return result.toString();
        }
    }

    private Object clearCache(Object[] args) {
        try {
            client(intArg(args, 1)).clearCache(str(args, 0));
            return "";
        } catch (Exception error) {
            return message(error);
        }
    }

    private Object local(Object[] args) {
        JsonObject result = new JsonObject();
        try {
            String operation = str(args, 0);
            String key = str(args, 1);
            String value = str(args, 2);
            if ("get".equals(operation)) {
                String saved = local.get(key);
                result.addProperty("found", saved != null);
                if (saved != null) result.add("value", Json.strict(saved));
            } else if ("set".equals(operation)) {
                local.set(key, value);
            } else if ("delete".equals(operation)) {
                local.delete(key);
            } else {
                throw new IllegalArgumentException("Invalid Local operation");
            }
        } catch (Exception error) {
            result.addProperty("error", message(error));
        }
        return result.toString();
    }

    /**
     * host.dialog(options, id, resolve, reject)：经 Runtime.dialog 调宿主 SpiderDialog
     * （协议与 FM 一致：结果 {"button":id,"values":{...}}）。非阻塞：resolve/reject 在用户交互后
     * 异步触发，action 双向更新经 dialogActions.action(id, event) 驱动。
     */
    private Object dialog(Object[] args) {
        JSObject options = (JSObject) arg(args, 0);
        Object resolve = arg(args, 2);
        Object reject = arg(args, 3);
        if (!(resolve instanceof JSFunction) || !(reject instanceof JSFunction)) return Boolean.FALSE;
        JSFunction onResolve = (JSFunction) resolve;
        JSFunction onReject = (JSFunction) reject;
        onResolve.hold();
        onReject.hold();
        pendingDialogs.add(onResolve);
        pendingDialogs.add(onReject);
        String settings = options == null ? "{}" : options.stringify();
        String dialogId = str(args, 1);
        CompletableFuture<String> result = Runtime.dialog(settings, event -> onAction(dialogId, event));
        result.whenComplete((value, error) -> {
            pendingDialogs.remove(onResolve);
            pendingDialogs.remove(onReject);
            submit(() -> {
                try {
                    if (error != null) onReject.call(null, message(error));
                    else onResolve.call(value == null ? null : ctx.parse(value));
                } catch (Throwable ignored) {
                } finally {
                    onResolve.release();
                    onReject.release();
                }
            });
        });
        return Boolean.TRUE;
    }

    /** SpiderDialog 按钮点击（主线程）→ dialogActions.action(id, event) → 返回 update JSON。 */
    private CompletableFuture<String> onAction(String id, String event) {
        CompletableFuture<String> result = new CompletableFuture<>();
        if (id == null) {
            result.complete("{}");
            return result;
        }
        submit(() -> {
            try {
                JSObject target = dialogActionsObj;
                if (target == null) {
                    result.complete("{}");
                    return;
                }
                JSObject eventObj = (JSObject) ctx.parse(event);
                Async.run(target, "action", id, eventObj).whenComplete((value, error) -> {
                    if (error != null) result.completeExceptionally(error);
                    else result.complete(value == null ? "{}" : value.toString());
                });
            } catch (Throwable error) {
                result.completeExceptionally(error);
            }
        });
        return result;
    }

    /** host.openWeb(options)：经 Runtime.openWeb 调宿主桥打开 WebViewDialog（fire-and-forget）。 */
    private Object openWeb(Object[] args) {
        JSObject options = (JSObject) arg(args, 0);
        return Runtime.openWeb(options == null ? "{}" : options.stringify()) ? Boolean.TRUE : Boolean.FALSE;
    }

    /** host.proxyUrl(params, local)：构造宿主代理地址。 */
    private Object proxyUrl(Object[] args) {
        JSObject params = (JSObject) arg(args, 0);
        boolean localAddress = !Boolean.FALSE.equals(bool(args, 1));
        StringBuilder url = new StringBuilder(Init.getServerAddress(localAddress) + "proxy?do=js&siteKey=" + siteKey);
        if (params != null) {
            for (String key : ctx.getKeys(params)) {
                Object value = params.get(key);
                if (value == null) continue;
                url.append('&').append(key).append('=').append(URLEncoder.encode(value.toString()));
            }
        }
        return url.toString();
    }

    private Object eval(Object[] args) {
        String source = str(args, 0);
        if (source == null) throw new IllegalArgumentException("Script source is required");
        JsonObject settings = args != null && args.length > 1 && args[1] instanceof JSObject ? json((JSObject) args[1]) : new JsonObject();
        try (QuickJSContext sub = QuickJSContext.create()) {
            sub.setConsole(new Console());
            sub.getGlobalObject().set("md5X", (com.whl.quickjs.wrapper.JSCallFunction) evalArgs -> Crypto.md5(str(evalArgs, 0)));
            if (settings.has("globals") && settings.get("globals").isJsonObject()) {
                for (Map.Entry<String, JsonElement> entry : settings.getAsJsonObject("globals").entrySet()) {
                    set(sub.getGlobalObject(), entry.getKey(), sub.parse(entry.getValue().toString()));
                }
            }
            Object result = sub.evaluate(source);
            return toJsValue(result, sub);
        }
    }

    private Object toJsValue(Object value, QuickJSContext sub) {
        if (value == null) return null;
        if (value instanceof JSObject object) return ctx.parse(object.stringify());
        if (value instanceof String || value instanceof Number || value instanceof Boolean) return value;
        return ctx.parse(String.valueOf(value));
    }

    private Object aesX(Object[] args) {
        return Crypto.aes(str(args, 0), Boolean.TRUE.equals(bool(args, 1)), str(args, 2), Boolean.TRUE.equals(bool(args, 3)), str(args, 4), str(args, 5), Boolean.TRUE.equals(bool(args, 6)));
    }

    private Object desX(Object[] args) {
        return Crypto.des(str(args, 0), Boolean.TRUE.equals(bool(args, 1)), str(args, 2), Boolean.TRUE.equals(bool(args, 3)), str(args, 4), str(args, 5), Boolean.TRUE.equals(bool(args, 6)));
    }

    private Object rsaX(Object[] args) {
        return Crypto.rsa(str(args, 0), Boolean.TRUE.equals(bool(args, 1)), Boolean.TRUE.equals(bool(args, 2)), str(args, 3), Boolean.TRUE.equals(bool(args, 4)), str(args, 5), Boolean.TRUE.equals(bool(args, 6)));
    }

    /** 供 JsSpider.proxy 识别 net.stream/net.streamBody 的 $tvStream 标记并取回底层流。 */
    public Object lookupStream(String token) {
        if (token == null) return null;
        Net.StreamResult stream = streams.get(token);
        if (stream != null) return stream;
        return bodies.get(token);
    }

    /**
     * host.streamBody(pull, cancel)：net.js 把 async iterable 包装成 pull(size)/cancel 两个异步函数。
     * 返回 {token}（net.js 包装为 code=200 + streamHandle，经 proxy $tvStream 交付宿主）。
     * 读取由宿主线程驱动（proxy 读流线程），pull 在 JS 线程执行（引擎泵 promise），不占用 JS 线程等待。
     */
    private Object streamBody(Object[] args) {
        JSFunction pull = (JSFunction) arg(args, 0);
        JSFunction cancel = (JSFunction) arg(args, 1);
        if (!(pull instanceof JSFunction)) throw new IllegalArgumentException("Stream body requires a pull function");
        pull.hold();
        if (cancel instanceof JSFunction) cancel.hold();
        String token = nextStream.incrementAndGet() + ":body";
        bodies.put(token, new StreamBodyResult(token, pull, cancel));
        JSObject reply = ctx.createJSObject();
        set(reply, "token", token);
        return reply;
    }

    private void releaseBody(String token) {
        StreamBodyResult body = bodies.remove(token);
        if (body != null) body.shutdown();
    }

    /** JS 生成器驱动的流：InputStream 交付宿主，read 时异步驱动 JS pull。 */
    private final class StreamBodyResult extends InputStream {

        private final String token;
        private final JSFunction pull;
        private final JSFunction cancel;
        private final java.util.concurrent.atomic.AtomicBoolean shutdown = new java.util.concurrent.atomic.AtomicBoolean();
        private volatile boolean closed;

        private StreamBodyResult(String token, JSFunction pull, JSFunction cancel) {
            this.token = token;
            this.pull = pull;
            this.cancel = cancel;
        }

        /** JS 线程执行 pull(size)，promise 完成后把 chunk 写入 buffer（Async.run 同款 promise 泵模式）。 */
        private CompletableFuture<Integer> readAsync(int size, ByteBuffer bytes) {
            CompletableFuture<Integer> result = new CompletableFuture<>();
            JSCallFunction success = value -> {
                Object chunk = value != null && value.length > 0 ? value[0] : null;
                byte[] data = null;
                if (chunk instanceof byte[] array) data = array;
                else if (chunk instanceof String text) data = text.getBytes(StandardCharsets.ISO_8859_1);
                if (data == null) result.complete(-1);
                else {
                    int count = Math.min(data.length, bytes.remaining());
                    bytes.put(data, 0, count);
                    result.complete(count);
                }
                return null;
            };
            JSCallFunction failure = args -> {
                result.completeExceptionally(new RuntimeException(args != null && args.length > 0 && args[0] != null ? args[0].toString() : "Stream body failed"));
                return null;
            };
            submit(() -> {
                try {
                    if (closed) {
                        result.completeExceptionally(new RuntimeException("Stream body is closed"));
                        return;
                    }
                    Object promise = pull.call(size);
                    if (promise instanceof JSObject) {
                        JSObject object = (JSObject) promise;
                        JSFunction then = object.getJSFunction("then");
                        JSFunction error = object.getJSFunction("catch");
                        if (then == null) success.call(new Object[]{promise});
                        else {
                            then.call(success);
                            if (error != null) error.call(failure);
                        }
                    } else success.call(new Object[]{promise});
                } catch (Throwable error) {
                    result.completeExceptionally(error);
                }
            });
            return result;
        }

        private void shutdown() {
            if (shutdown.getAndSet(true)) return;
            closed = true;
            submit(() -> {
                try {
                    if (cancel != null) cancel.call();
                } catch (Throwable ignored) {
                } finally {
                    try {
                        pull.release();
                        if (cancel != null) cancel.release();
                    } catch (Throwable ignored) {
                    }
                }
            });
        }

        @Override
        public int read() throws java.io.IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) == -1 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws java.io.IOException {
            if (closed) throw new java.io.IOException("Stream body is closed");
            if (length == 0) return 0;
            try {
                ByteBuffer bytes = ByteBuffer.allocate(length);
                Integer count = readAsync(length, bytes).get();
                if (count == null || count == -1) {
                    closed = true;
                    return -1;
                }
                bytes.flip();
                bytes.get(buffer, offset, count);
                return count;
            } catch (Exception error) {
                throw new java.io.IOException(message(error));
            }
        }

        @Override
        public void close() {
            closed = true;
            releaseBody(token);
        }
    }


    /** 释放全部资源：net.close 级联取消请求、串流、连接与会话。 */
    public void close() {
        for (SocketConn conn : new ArrayList<>(sockets.values())) {
            NetSocket socket = conn.socket;
            if (socket != null) socket.cancel();
            conn.release();
        }
        sockets.clear();
        for (String token : new ArrayList<>(streams.keySet())) release(token);
        for (String token : new ArrayList<>(bodies.keySet())) releaseBody(token);
        for (Net session : new ArrayList<>(sessions.values())) session.close();
        sessions.clear();
        loads.clear();
        for (JSFunction function : new ArrayList<>(pendingDialogs)) {
            try {
                function.release();
            } catch (Throwable ignored) {
            }
        }
        pendingDialogs.clear();
        if (dialogActionsObj != null) {
            try {
                dialogActionsObj.release();
            } catch (Throwable ignored) {
            }
            dialogActionsObj = null;
        }
        net.close();
    }

    private static final class SocketConn {

        private final JSFunction callback;
        private volatile NetSocket socket;
        private volatile boolean released;

        private SocketConn(JSFunction callback) {
            this.callback = callback;
        }

        private void release() {
            if (released) return;
            released = true;
            callback.release();
        }
    }
}
