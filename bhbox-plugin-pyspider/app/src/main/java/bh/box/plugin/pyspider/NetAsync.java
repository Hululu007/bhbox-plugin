package bh.box.plugin.pyspider;

import androidx.annotation.Keep;

import com.github.catvod.net.Net;
import com.github.catvod.net.NetOptions;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;

/**
 * 宿主异步 API 反射桥：宿主（tv.box.bh 4.x）R8 将 java9 CompletableFuture 混淆为
 * 随机类名，插件按编译期签名直调 cachedAsync/socketAsync/requestStreamAsync 会因
 * 返回类型不匹配抛 NoSuchMethodError。本类运行时解析目标方法（getMethod 按参数
 * 类型匹配，返回类型不参与），返回值一律按系统 Future 接口接收（宿主混淆类实现了
 * java.util.concurrent.Future）。
 *
 * cachedAsync 的 loader 参数是 java.util.function.Supplier（API 24+ 类型）：经
 * Proxy 动态实现并在被宿主调用时才启动 daemon 线程执行 Python loader（命中缓存
 * 则不执行），结果回填预构造的宿主 future——按方法形状匹配 complete/complete-
 * Exceptionally（各自形状在 CompletableFuture 中唯一且 public，混淆类同样适用），
 * 不依赖任何混淆名，兼容混淆与未混淆的宿主。
 *
 * Supplier 类型仅在运行时 Class.forName 加载，插件 dex 不含 java.util.function/
 * java9 引用（SDK 23 红线）。API 23 设备上宿主 cachedAsync 签名本身无法解析，
 * cached 功能不可用属宿主限制，错误经 Future.get 透传给 Python。
 */
@Keep
final class NetAsync {

    private static volatile Class<?> supplierType;
    private static volatile Method cachedAsync, socketAsync, streamAsync, complete, fail;

    private NetAsync() {
    }

    /** 反射调用 socketAsync，返回值按 Future 接收 */
    static Future<?> socket(Net net, String url, NetOptions options) throws Exception {
        Method method = socketAsync;
        if (method == null) {
            synchronized (NetAsync.class) {
                if (socketAsync == null) socketAsync = Net.class.getMethod("socketAsync", String.class, NetOptions.class);
                method = socketAsync;
            }
        }
        return (Future<?>) method.invoke(net, url, options);
    }

    /** 反射调用 requestStreamAsync，返回值按 Future 接收 */
    static Future<?> stream(Net net, String url, NetOptions options) throws Exception {
        Method method = streamAsync;
        if (method == null) {
            synchronized (NetAsync.class) {
                if (streamAsync == null) streamAsync = Net.class.getMethod("requestStreamAsync", String.class, NetOptions.class);
                method = streamAsync;
            }
        }
        return (Future<?>) method.invoke(net, url, options);
    }

    /**
     * 宿主 cachedAsync 反射调用：loader 经 Proxy 实现 Supplier，被宿主调用时才
     * 启动 daemon 线程执行，结果回填预构造的宿主 future（命中缓存则 loader 不执行）。
     */
    static Future<?> cached(Net net, String key, String options, Callable<String> loader) throws Exception {
        Method method = cachedAsync();
        Object pending = pending(method.getReturnType());
        Object supplier = supplierOf(() -> {
            start(loader, pending);
            return pending;
        });
        return (Future<?>) method.invoke(net, key, options, supplier);
    }

    /** refresh 同走 cachedAsync（stale=false 仅更新缓存），loader 失败打日志 */
    static void refresh(Net net, String key, String options, Callable<String> loader) {
        try {
            Method method = cachedAsync();
            Object pending = pending(method.getReturnType());
            Object supplier = supplierOf(() -> {
                start(() -> {
                    try {
                        return loader.call();
                    } catch (Throwable error) {
                        com.github.catvod.utils.LOG.e("PySpider", "refresh " + key + ": " + error.getMessage());
                        throw error;
                    }
                }, pending);
                return pending;
            });
            method.invoke(net, key, options, supplier);
        } catch (Throwable error) {
            com.github.catvod.utils.LOG.e("PySpider", "refresh " + key + ": " + error.getMessage());
        }
    }

    private static Method cachedAsync() throws Exception {
        Method method = cachedAsync;
        if (method == null) {
            synchronized (NetAsync.class) {
                if (cachedAsync == null) cachedAsync = Net.class.getMethod("cachedAsync", String.class, String.class, supplier());
                method = cachedAsync;
            }
        }
        return method;
    }

    /** java.util.function.Supplier：API 24+ 类型，反射加载避免插件 dex 引用（SDK 23 红线） */
    private static Class<?> supplier() throws Exception {
        Class<?> cls = supplierType;
        if (cls == null) {
            synchronized (NetAsync.class) {
                if (supplierType == null) supplierType = Class.forName("java.util.function.Supplier");
                cls = supplierType;
            }
        }
        return cls;
    }

    /** 构造宿主 future 实例并解析回填方法（首次解析后缓存，实例每次新建） */
    private static Object pending(Class<?> type) throws Exception {
        if (complete == null) {
            synchronized (NetAsync.class) {
                if (complete == null) {
                    complete = shape(type, boolean.class, Object.class);
                    fail = shape(type, boolean.class, Throwable.class);
                }
            }
        }
        return type.getDeclaredConstructor().newInstance();
    }

    /** 形状匹配：owner 自声明的 public 实例方法中返回类型/单参数类型唯一命中 */
    private static Method shape(Class<?> owner, Class<?> returns, Class<?> param) throws NoSuchMethodException {
        Method found = null;
        for (Method method : owner.getDeclaredMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (method.getReturnType() != returns || params.length != 1 || params[0] != param) continue;
            int flags = method.getModifiers();
            if (!Modifier.isPublic(flags) || Modifier.isStatic(flags) || method.isSynthetic()) continue;
            if (found != null) throw new NoSuchMethodException("Ambiguous shape " + returns.getName() + " (" + param.getName() + ") in " + owner.getName());
            found = method;
        }
        if (found == null) throw new NoSuchMethodException("No shape " + returns.getName() + " (" + param.getName() + ") in " + owner.getName());
        return found;
    }

    /** Proxy 动态实现 Supplier（单抽象方法 get，无 default 方法），调用时执行 handler */
    private static Object supplierOf(Callable<Object> handler) throws Exception {
        return Proxy.newProxyInstance(NetAsync.class.getClassLoader(), new Class<?>[]{supplier()}, (proxy, method, args) -> handler.call());
    }

    /** daemon 线程执行 loader（防宿主线程池死锁），结果回填宿主 future */
    private static void start(Callable<String> loader, Object pending) {
        Thread worker = new Thread(() -> {
            try {
                complete.invoke(pending, loader.call());
            } catch (Throwable error) {
                if (error instanceof InterruptedException) Thread.currentThread().interrupt();
                try {
                    fail.invoke(pending, unwrap(error));
                } catch (Throwable ignored) {
                }
            }
        }, "PySpider cache loader");
        worker.setDaemon(true);
        worker.start();
    }

    /** Method.invoke 会把 target 抛出的任何异常包进 InvocationTargetException，剥壳保留原始异常链 */
    private static Throwable unwrap(Throwable error) {
        return error instanceof InvocationTargetException && error.getCause() != null ? error.getCause() : error;
    }
}
