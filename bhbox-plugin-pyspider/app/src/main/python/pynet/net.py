"""Spider 源脚本的宿主网络能力桥接（对齐 FM chaquo runtime/net.py）。

包名 pynet：避免与既有 runtime.py（Spider 源命名空间运行时）同名冲突
——Chaquopy AssetFinder 打包时同名模块会冲突，runtime 被解析为空包导致
from runtime import Runtime 报 ImportError。

Java 侧经 app.bindNet 注入 NetAdapter/LocalAdapter/JsAdapter 实例，
源脚本以 self.net / self.local / self.js 使用：
- net: req/ws/batch/map/cached/refresh/peek/clearCache/stream/openStream/connect/download/sleep/cookie
- local: 按站点的键值存储（get/set/delete）
- js: 经宿主 QuickJS 沙箱执行 JS 片段（eval）

适配点：BHBox catvod Net 无 reqParts/wsParts/jsonText/map/cached(Callable)，
插件 Java 侧以 NetFacade 组合补齐（reqParts/wsParts/jsonText/cached/refresh）；
batch/map 无 Java 级并发 API，在 Python 侧线程池驱动（limit 并发，首个异常即停）。
"""
import json
from threading import Lock

_listener_type = None
_listener_lock = Lock()


def _invalid_constant(value):
    raise ValueError("Invalid JSON constant: " + value)


def _milliseconds(value, name):
    if isinstance(value, bool) or not isinstance(value, int):
        raise TypeError(f"{name!s} requires integer milliseconds")
    if value < 0 or value > 9223372036854775807:
        raise ValueError(f"{name!s} milliseconds must be between 0 and Long.MAX_VALUE")
    return value


def _cache_options(options, name):
    _milliseconds(options.get("ttl"), name)
    for flag in ("stale", "persist"):
        if flag in options and not isinstance(options[flag], bool):
            raise TypeError(f"{name!s} {flag!s} requires a boolean")


class JsAdapter:
    def __init__(self, native):
        self._native = native

    def eval(self, source, options=None):
        if not isinstance(source, str) or options is not None and not isinstance(options, dict):
            raise TypeError("Script requires source and an options dict")
        if self._native is None:
            raise RuntimeError("Script bridge is unavailable")
        settings = json.dumps({} if options is None else options, ensure_ascii=False, allow_nan=False)
        return json.loads(self._native.eval(source, settings))


def _listener_class():
    global _listener_type
    with _listener_lock:
        if _listener_type is None:
            from java import dynamic_proxy, jclass

            class Listener(dynamic_proxy(jclass("com.github.catvod.net.NetSocket$Listener"))):
                def __init__(self, callback):
                    super().__init__()
                    self._callback = callback

                def accept(self, socket, event):
                    metadata, content = event.parts()
                    value = json.loads(metadata)
                    if value["type"] == "message":
                        value["content"] = bytes(content) if value["binary"] else content
                    self._callback(SocketAdapter(socket), value)

            _listener_type = Listener
        return _listener_type


class SocketAdapter:
    def __init__(self, native):
        self._native = native

    def send(self, data):
        if not isinstance(data, (str, bytes, bytearray)):
            raise TypeError("send requires text or bytes")
        return self._native.send(data)

    def close(self):
        self._native.close()

    def cancel(self):
        self._native.cancel()

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc_value, traceback):
        self.close()


class StreamAdapter:
    def __init__(self, native):
        self._native = native
        metadata = json.loads(native.metadata())
        self.code = metadata["code"]
        self.headers = metadata["headers"]
        self.contentType = metadata["contentType"]

    def read(self, size=65536):
        if isinstance(size, bool) or not isinstance(size, int) or not 1 <= size <= 1048576:
            raise ValueError("Chunk size must be 1..1048576 bytes")
        chunk = self._native.readChunk(size)
        return None if chunk is None else bytes(chunk)

    def close(self):
        self._native.close()

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc_value, traceback):
        self.close()


class _StreamBody:
    """代理流迭代器包装：pull(size) 供 Java ProxyBody 拉取，close 幂等（对齐 FM _StreamBody）。"""

    def __init__(self, source):
        self._iterator = iter(source)
        self._chunk = None

    def pull(self, size):
        if self._chunk is None or not self._chunk:
            try:
                value = next(self._iterator)
            except StopIteration:
                return None
            if not isinstance(value, (bytes, bytearray, memoryview)):
                raise TypeError("Stream body must yield bytes")
            self._chunk = memoryview(value).cast("B")
        result = self._chunk[:size].tobytes()
        self._chunk = self._chunk[size:]
        return result

    def close(self):
        self._chunk = None
        close = getattr(self._iterator, "close", None)
        if close is not None:
            close()


class NetAdapter:
    def __init__(self, native, user_agent=None, streams=None, js=None):
        self._native = native
        self._user_agent = user_agent
        self._streams = streams
        self._js = js

    def session(self):
        return NetAdapter(self._native.session(), self._user_agent, self._streams, self._js)

    def openStream(self, url, options=None):
        return StreamAdapter(self._open_stream(url, options))

    def stream(self, source, options=None):
        if isinstance(source, str):
            body = StreamAdapter(self._open_stream(source, options))
            result = {'code': body.code, 'headers': body.headers, 'contentType': body.contentType}
        else:
            if options is not None and (not isinstance(options, dict) or options):
                raise TypeError("Stream body does not accept request options")
            if not hasattr(source, '__iter__'):
                raise TypeError("Stream body requires a byte iterable")
            if self._streams is None:
                raise RuntimeError("Stream bridge is unavailable")
            body = self._streams.body(_StreamBody(source))
            result = {"code": 200, "headers": {}, "contentType": "application/octet-stream"}
        result["stream"] = body
        return result

    def _open_stream(self, url, options):
        if not isinstance(url, str) or options is not None and not isinstance(options, dict):
            raise TypeError("Stream requires a URL and options dict")
        if self._streams is None:
            raise RuntimeError("Stream bridge is unavailable")
        settings = json.dumps({} if options is None else options, ensure_ascii=False, allow_nan=False)
        return self._streams.open(self._native, url, settings)

    def getUserAgent(self):
        return "" if self._user_agent is None else self._user_agent.getUserAgent()

    def sleep(self, ms):
        self._native.sleep(_milliseconds(ms, "sleep"))

    def cached(self, key, options, loader):
        return json.loads(self.cachedText(key, options, loader))

    def cachedText(self, key, options, loader):
        if not isinstance(key, str) or not key:
            raise ValueError("cached requires a nonempty string key")
        if not isinstance(options, dict):
            raise TypeError("cached requires an options dict")
        _cache_options(options, "cached")
        if not callable(loader):
            raise TypeError("cached requires a callable loader")
        from bh.box.plugin.pyspider import CacheException

        options = json.dumps(options)
        try:
            return self._native.cached(key, options, _loader_class()(loader))
        except CacheException as failure:
            error = failure.error()
        raise error

    def clearCache(self, key=None):
        self._native.clearCache(key)

    def refresh(self, key, options, loader):
        if not isinstance(key, str) or not key or not isinstance(options, dict) or not callable(loader):
            raise ValueError("refresh requires a key, options and callable loader")
        _cache_options(options, "refresh")
        self._native.refresh(key, json.dumps(options), _loader_class()(loader))

    def peek(self, key):
        value = self._native.peek(key)
        return None if value is None else json.loads(value)

    def json(self, url, options=None):
        options = {} if options is None else options
        text = self._native.jsonText(url, json.dumps(options, ensure_ascii=False, allow_nan=False))
        return json.loads(text, parse_constant=_invalid_constant)

    def getCookie(self, url):
        return self._native.getCookie(url)

    def setCookie(self, url, cookie):
        return self._native.setCookie(url, cookie)

    def close(self):
        self._native.close()

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc_value, traceback):
        self.close()

    def req(self, url, options=None):
        return self._request(self._native.reqParts, url, options)

    def batch(self, requests, limit=4):
        if not isinstance(requests, list) or isinstance(limit, bool) or not isinstance(limit, int) or limit < 1:
            raise ValueError("batch requires a request list and positive limit")
        for item in requests:
            if not isinstance(item, dict) or not isinstance(item.get("url"), str) or item.get("options") is not None and not isinstance(item["options"], dict):
                raise ValueError("Invalid batch request")
        # BHBox Net 无并发 batch API：Python 线程池按 limit 并发驱动单请求
        import threading

        results = [None] * len(requests)
        errors = [None]

        def worker(begin):
            for index in range(begin, len(requests)):
                if errors[0] is not None:
                    return
                item = requests[index]
                try:
                    results[index] = self.req(item["url"], item.get("options") or {})
                except BaseException as error:
                    if errors[0] is None:
                        errors[0] = error
                    return

        threads = []
        for begin in range(min(limit, len(requests))):
            thread = threading.Thread(target=worker, args=(begin,))
            threads.append(thread)
            thread.start()
        for thread in threads:
            thread.join()
        if errors[0] is not None:
            raise errors[0]
        return results

    def map(self, items, mapper, limit=4):
        if not isinstance(items, list) or not callable(mapper) or type(limit) is not int or not 1 <= limit <= 2147483647:
            raise ValueError("map requires a list, callable mapper and positive limit")
        import threading

        results = [None] * len(items)
        errors = [None]

        def worker(begin):
            for index in range(begin, len(items)):
                if errors[0] is not None:
                    return
                try:
                    results[index] = mapper(items[index], index)
                except BaseException as error:
                    if errors[0] is None:
                        errors[0] = error
                    return

        threads = []
        for begin in range(min(limit, len(items))):
            thread = threading.Thread(target=worker, args=(begin,))
            threads.append(thread)
            thread.start()
        for thread in threads:
            thread.join()
        if errors[0] is not None:
            raise errors[0]
        return results

    def download(self, url, path, options=None):
        from java.io import File

        settings = json.dumps({} if options is None else options, ensure_ascii=False, allow_nan=False)
        self._native.download(url, settings, File(str(path)))

    def ws(self, url, options=None):
        return self._request(self._native.wsParts, url, options)

    def connect(self, url, options, callback):
        if not callable(callback):
            raise TypeError("connect requires a callable listener")
        options = {} if options is None else options
        settings = json.dumps(options, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
        return SocketAdapter(self._native.connect(url, settings, _listener_class()(callback)))

    @staticmethod
    def _request(method, url, options):
        options = {} if options is None else options
        settings = json.dumps(options, ensure_ascii=False, separators=(",", ":"))
        return NetAdapter._parts(method(url, settings), options)

    @staticmethod
    def _parts(parts, options):
        metadata, content = parts
        result = json.loads(metadata)
        if "error" not in result:
            if options.get("buffer") == 3:
                content = bytes(content)
            elif not isinstance(content, str):
                content = list(content)
        result["content"] = content
        return result


def _loader_class():
    from java import dynamic_proxy
    from java.util.concurrent import Callable
    from bh.box.plugin.pyspider import CacheException

    class Loader(dynamic_proxy(Callable)):
        def __init__(self, loader):
            super().__init__()
            self._loader = loader

        def call(self):
            try:
                return json.dumps(self._loader(), ensure_ascii=False, separators=(",", ":"), allow_nan=False)
            except CacheException:
                raise
            except BaseException as error:
                raise CacheException(error) from None

    return Loader


class LocalAdapter:
    def __init__(self, native):
        self._native = native

    def get(self, key, default=None):
        value = self._native.get(key)
        return default if value is None else json.loads(value)

    def set(self, key, value):
        value = json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
        self._native.set(key, value)

    def delete(self, key):
        self._native.delete(key)
