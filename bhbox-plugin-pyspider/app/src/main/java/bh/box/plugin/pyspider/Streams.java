package bh.box.plugin.pyspider;

import androidx.annotation.Keep;

import com.chaquo.python.PyObject;
import com.github.catvod.net.Net;
import com.github.catvod.net.NetOptions;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * Python 侧 net.stream/openStream 的流桥（对齐 FM Streams）。
 * StreamAdapter 经 open() 拿 StreamReader（requestStreamAsync + readChunk）；
 * body() 把 Python 字节迭代器包成 ProxyBody InputStream（localProxy 流式回吐），
 * Scope 跟踪代理流生命周期（ProxyBody.close 级联取消在途请求并关 reader）。
 * requestStreamAsync 经 NetAsync 反射调用（宿主返回混淆 CF，编译期签名不可直调）。
 */
@Keep
public final class Streams implements AutoCloseable {

    private final Set<Object> pending = new HashSet<>();
    private final ThreadLocal<Scope> current = new ThreadLocal<>();
    private boolean closed;

    public StreamReader open(NetFacade facade, String url, String options) throws IOException {
        synchronized (pending) {
            if (closed) throw new IOException("Stream owner closed");
        }
        Future<?> future;
        try {
            future = NetAsync.stream(facade.net(), url, NetOptions.from(options));
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("Stream request failed", error);
        }
        try {
            StreamReader reader = new StreamReader((Net.StreamResult) future.get(), this);
            synchronized (pending) {
                if (closed) {
                    reader.close();
                    throw new IOException("Stream owner closed");
                }
                pending.add(reader);
            }
            return reader;
        } catch (InterruptedException error) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            InterruptedIOException failure = new InterruptedIOException("Stream request interrupted");
            failure.initCause(error);
            throw failure;
        } catch (ExecutionException error) {
            throw new IOException("Stream request failed", error.getCause());
        }
    }

    /** Python 字节迭代器 → InputStream（localProxy 流式响应体） */
    public InputStream body(PyObject source) {
        synchronized (pending) {
            if (closed) throw new IllegalStateException("Stream owner closed");
            ProxyBody body = new ProxyBody(this, source, new Scope());
            pending.add(body);
            return body;
        }
    }

    /** 在 Scope 上下文中回调 Python（代理流读取线程标记，close 时级联） */
    PyObject call(Scope scope, PyObject source, String method, Object... args) {
        Scope previous = current.get();
        current.set(scope);
        try {
            return source.callAttr(method, args);
        } finally {
            if (previous == null) current.remove();
            else current.set(previous);
        }
    }

    void release(Object body) {
        synchronized (pending) {
            pending.remove(body);
        }
    }

    @Override
    public void close() {
        ArrayList<Object> active;
        synchronized (pending) {
            if (closed) return;
            closed = true;
            active = new ArrayList<>(pending);
            pending.clear();
        }
        Throwable failure = null;
        for (Object item : active) {
            try {
                if (item instanceof ProxyBody body) body.close();
                else ((StreamReader) item).close();
            } catch (RuntimeException | Error error) {
                if (failure == null) failure = error;
                else if (failure != error) failure.addSuppressed(error);
            }
        }
        if (failure instanceof RuntimeException error) throw error;
        if (failure instanceof Error error) throw error;
    }

    /** 代理流生命周期跟踪（对齐 FM Streams.Scope）：close 时取消在途 pull 并标记关闭 */
    static final class Scope {

        private boolean closed;

        synchronized void checkOpen() throws IOException {
            if (closed) throw new IOException("Proxy stream closed");
        }

        synchronized void close() {
            closed = true;
        }
    }
}
