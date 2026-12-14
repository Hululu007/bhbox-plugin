package bh.box.plugin.pyspider;

import androidx.annotation.Keep;

import com.chaquo.python.PyObject;

/**
 * Python 缓存 loader 异常包装：把 Python 侧原始异常经 Java 异常链带回 Python
 * （对齐 FM CacheException 协议），NetAdapter.cachedText 捕获后重抛原异常。
 * 仅被 Python 反射（jclass/dynamic_proxy Callable 内 raise）引用，必须 Keep 防裁剪。
 */
@Keep
public final class CacheException extends RuntimeException {

    private final PyObject error;

    public CacheException(PyObject error) {
        super("Python cache loader failed");
        this.error = error;
    }

    @Keep
    public PyObject error() {
        return error;
    }
}
