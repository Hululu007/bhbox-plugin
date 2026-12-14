package bh.box.plugin.pyspider;

import com.chaquo.python.PyObject;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Python 字节迭代器 → Java InputStream 流桥（对齐 FM ProxyBody）：
 * localProxy 返回 [code, mime, iterable, headers] 时 iterable 逐块 pull，
 * 宿主 /proxy 路由经 newChunkedResponse 边读边回吐，大响应不整包进内存。
 * 迭代块必须为 bytes；块大小不限于 CHUNK_SIZE（宿主 chunked 分块自行切分）。
 */
final class ProxyBody extends InputStream {

    private static final int CHUNK_SIZE = 65536;

    private final Streams streams;
    private final PyObject source;
    private final Streams.Scope scope;
    private final Object readLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean released = new AtomicBoolean();
    private byte[] bytes;
    private int position;

    ProxyBody(Streams streams, PyObject source, Streams.Scope scope) {
        this.streams = streams;
        this.source = source;
        this.scope = scope;
    }

    @Override
    public int read() throws IOException {
        byte[] value = new byte[1];
        return read(value, 0, 1) == -1 ? -1 : value[0] & 255;
    }

    @Override
    public int read(byte[] target, int offset, int length) throws IOException {
        int capacity = target.length;
        if (offset < 0 || length < 0 || length > capacity - offset) throw new IndexOutOfBoundsException();
        if (length == 0) return 0;
        synchronized (readLock) {
            Throwable failure = null;
            try {
                if (closed.get()) return -1;
                return readChunk(target, offset, length);
            } catch (IOException | RuntimeException | Error error) {
                failure = error;
                closeAfterFailure(error);
                throw error;
            } finally {
                releaseSource(failure);
            }
        }
    }

    private int readChunk(byte[] target, int offset, int length) throws IOException {
        if (bytes == null || position == bytes.length) {
            bytes = nextChunk();
            position = 0;
            if (bytes == null) return -1;
        }
        int count = Math.min(length, bytes.length - position);
        System.arraycopy(bytes, position, target, offset, count);
        position += count;
        return count;
    }

    private byte[] nextChunk() throws IOException {
        try {
            while (!closed.get()) {
                PyObject value = streams.call(scope, source, "pull", CHUNK_SIZE);
                if (value == null) {
                    close();
                    return null;
                }
                byte[] chunk = value.toJava(byte[].class);
                if (chunk.length == 0) continue;
                return closed.get() ? null : chunk;
            }
            return null;
        } catch (RuntimeException error) {
            throw new IOException("Proxy stream failed", error);
        }
    }

    private void closeAfterFailure(Throwable failure) {
        try {
            close();
        } catch (RuntimeException | Error closing) {
            if (closing != failure) failure.addSuppressed(closing);
        }
    }

    /** 迭代器关闭仅执行一次（正常耗尽或异常/显式 close 后），Python 侧生成器 close 安全幂等 */
    private void releaseSource(Throwable failure) {
        try {
            if (closed.get() && released.compareAndSet(false, true)) {
                bytes = null;
                streams.call(scope, source, "close");
            }
        } catch (RuntimeException | Error closing) {
            if (failure == null) throw closing;
            if (closing != failure) failure.addSuppressed(closing);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        streams.release(this);
        scope.close();
    }
}
