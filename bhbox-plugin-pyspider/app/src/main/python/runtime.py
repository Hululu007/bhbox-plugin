"""Spider 源脚本的独立命名空间运行时。

每个源一个 Runtime：模块在 _tv_py_<uuid>.<name> 下 exec 于全新 __dict__。
解决 SourceFileLoader.load_module 原地重执行模块顶层导致的问题——源脚本
"保存 socket.getaddrinfo 再替换" 的顶层 patch 在共享 __dict__ 下会自引用成
闭环（_ORIG_GETADDRINFO 指回自己），任何 DNS 解析无限递归 → stack overflow
→ APP SIGABRT 闪退。独立命名空间下重载时旧模块整体丢弃，永不闭环。
"""
import hashlib
import os
import shutil
import sys
import threading
import types
import uuid

import requests
from importlib.machinery import ModuleSpec
from urllib.parse import urljoin, urlsplit


class SourceNotFoundError(FileNotFoundError):
    pass


class Runtime(object):
    def __init__(self, cache, source):
        identity = hashlib.sha256(source.encode('utf-8')).hexdigest()[:16]
        generation = uuid.uuid4().hex
        self._cache_root = os.path.realpath(cache)
        self.directory = os.path.join(self._cache_root, identity, generation)
        self.namespace = '_tv_py_' + generation
        self.source = source
        entry = os.path.basename(urlsplit(source).path).split('.py')[0]
        self.entry = entry if entry.isidentifier() else 'spider'
        self._lock = threading.RLock()
        self._closed = False
        self._modules = {}
        self._spiders = {}
        self._declared = set()
        os.makedirs(self.directory, exist_ok=True)
        self._package('')
        sys.meta_path.insert(0, self)

    # ---- 资源读取：http(s) 远程 / file:// / 本地路径 ----
    def _read(self, api):
        parsed = urlsplit(api)
        if parsed.scheme in ('http', 'https'):
            return self._read_remote(api)
        if parsed.scheme == 'file':
            api = parsed.netloc + parsed.path if parsed.netloc else parsed.path
        try:
            with open(api, 'rb') as stream:
                return stream.read()
        except FileNotFoundError:
            # 内联脚本入口由 app.download() 预先落盘，Runtime 不会收到内联 api；
            # 本地路径缺失即依赖缺失，抛给 _import hook 回退内置 import（对齐 FM）
            raise SourceNotFoundError(api) from None

    def _read_remote(self, api):
        rsp = requests.get(api, allow_redirects=True, timeout=15, verify=False)
        if not 200 <= rsp.status_code < 300:
            raise SourceNotFoundError('HTTP ' + str(rsp.status_code))
        return rsp.content

    # ---- 包结构 ----
    def _package(self, name):
        full_name = self.namespace + ('.' + name if name else '')
        with self._lock:
            self._check_open()
            if name in self._modules:
                return self._modules[name]
            module = types.ModuleType(full_name)
            module.__package__ = full_name
            module.__path__ = [os.path.join(self.directory, *name.split('.')) if name else self.directory]
            module.__spec__ = ModuleSpec(full_name, loader=self, is_package=True)
            self._register(name, module)
            return module

    def _register(self, name, module):
        self._modules[name] = module
        sys.modules[module.__name__] = module

    def _remove(self, name, module):
        if self._modules.get(name) is not module:
            return
        self._modules.pop(name, None)
        if sys.modules.get(module.__name__) is module:
            sys.modules.pop(module.__name__, None)

    def _resolve(self, reference):
        if urlsplit(self.source).scheme in ('http', 'https', 'file'):
            return urljoin(self.source, reference)
        return os.path.join(os.path.dirname(os.path.abspath(self.source)), reference)

    def _download(self, name, source=None):
        path = os.path.join(self.directory, *name.split('.')) + '.py'
        with self._lock:
            self._check_open()
            if os.path.isfile(path):
                with open(path, 'rb') as stream:
                    return stream.read()
        # 网络读取不持锁，避免慢源阻塞其他操作
        payload = self._read(source if source is not None else self._resolve(name + '.py'))
        with self._lock:
            self._check_open()
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, 'wb') as stream:
                stream.write(payload)
        return payload

    # ---- import hook ----
    def find_spec(self, fullname, path=None, target=None):
        if not fullname.startswith(self.namespace + '.'):
            return None
        name = fullname[len(self.namespace) + 1:]
        with self._lock:
            self._check_open()
            known = os.path.isfile(os.path.join(self.directory, *name.split('.')) + '.py') or name in self._declared
            package = os.path.isfile(os.path.join(self.directory, *name.split('.'), '__init__.py')) \
                or any(os.path.isfile(os.path.join(self.directory, *(name + '.' + item).split('.')) + '.py')
                       for item in self._entries())
        return ModuleSpec(fullname, self, is_package=known or package)

    def _entries(self):
        try:
            return [item[:-3] for item in os.listdir(self.directory) if item.endswith('.py')]
        except OSError:
            return []

    def create_module(self, spec):
        return None

    def exec_module(self, module):
        name = module.__name__[len(self.namespace) + 1:]
        package = os.path.isfile(os.path.join(self.directory, *name.split('.'), '__init__.py'))
        with self._lock:
            self._check_open()
            if package:
                module.__path__ = [os.path.join(self.directory, *name.split('.'))]
            # 注入运行时 _import 作为 __import__（import hook 自动下载缺失依赖）；
            # __builtins__ 在 exec 上下文里可能是 dict 或特殊对象，统一走标准库 builtins 模块
            import builtins as _builtins_module

            module.__dict__['__builtins__'] = dict(vars(_builtins_module), __import__=self._import)
            payload = self._download(name + '.__init__' if package else name)
            path = os.path.join(self.directory, *name.split('.')) + ('/__init__.py' if package else '.py')
            self._register(name, module)
        exec(compile(payload, path, 'exec'), module.__dict__)

    def _name(self, name):
        """依赖名规整：去 ./ 与 .py 后缀，斜杠转点（非法标识符名暂不支持，与预声明一致）。"""
        reference = str(name)
        if reference.startswith('./'):
            reference = reference[2:]
        if reference.endswith('.py'):
            reference = reference[:-3]
        if not reference:
            raise ValueError('invalid Python dependency name')
        name = reference.replace('/', '.')
        if any(not part.isidentifier() for part in name.split('.')):
            raise ValueError('invalid Python dependency name: ' + str(name))
        return name

    def _import(self, name, globals=None, locals=None, fromlist=(), level=0):
        """源脚本 import hook：先查本运行时已知文件，缺失时回源目录自动下载（对齐 FM _import）。

        相对 import（level>0）限制在本运行时命名空间内；未知名字回退内置 __import__，
        ModuleNotFoundError 且顶层名未知时尝试从源目录下载同名 .py 后再加载。
        """
        import builtins as _builtins
        with self._lock:
            self._check_open()
            known = any(item == name or item.startswith(name + '.') for item in self._declared)
        if level:
            package = (globals or {}).get('__package__', '')
            prefix = package.split('.')
            if level > len(prefix) or prefix[0] != self.namespace:
                raise ImportError('relative import outside Python spider runtime')
            local_name = '.'.join(prefix[1:len(prefix) - level + 1])
            local_name = '.'.join(filter(None, (local_name, name)))
            return self.load_module(local_name) if local_name else self._package('')
        if known:
            return self.load_module(name)
        try:
            return _builtins.__import__(name, globals, locals, fromlist, level)
        except ModuleNotFoundError as error:
            if error.name != name.split('.')[0]:
                raise
            try:
                self._download(name)
            except SourceNotFoundError:
                raise error from None
            self._declared.add(name)
            return self.load_module(name)

    def load_module(self, name):
        with self._lock:
            self._check_open()
        import importlib
        module = importlib.import_module(self.namespace + '.' + name)
        return module

    # ---- Spider 创建 ----
    def prepare(self):
        """预下载入口脚本，后续 load_module 即可就地 import。"""
        self._download(self.entry, self.source)

    def spider(self):
        module = self.load_module(self.entry)
        cls = getattr(module, 'Spider', None)
        if not isinstance(cls, type):
            raise TypeError('Python source must export a Spider class')
        spider = cls()
        return self.bind(spider)

    def loadSpider(self, name):
        return self.load_module(name).Spider()

    def bind(self, spider):
        with self._lock:
            self._check_open()
            spider.runtime = self
            self._spiders[id(spider)] = spider
        return spider

    def bind_helpers(self, spider):
        """把宿主注入的 net/local/js/dialog 传播给 loadSpider 创建的依赖 Spider。"""
        with self._lock:
            self._check_open()
            helpers = (getattr(spider, 'net', None), getattr(spider, 'local', None),
                       getattr(spider, 'js', None), getattr(spider, 'dialog', None))
            for child in self._spiders.values():
                if child is spider:
                    continue
                for index, key in enumerate(('net', 'local', 'js', 'dialog')):
                    if helpers[index] is not None:
                        setattr(child, key, helpers[index])

    def _check_open(self):
        if self._closed:
            raise RuntimeError('Python spider runtime is closed')

    def close(self):
        with self._lock:
            if self._closed:
                return
            self._closed = True
            directory = os.path.realpath(self.directory)
            cache_root = os.path.realpath(self._cache_root)
            if os.path.commonpath((directory, cache_root)) != cache_root or directory == cache_root:
                raise ValueError('Python runtime directory is outside its cache')
            if self in sys.meta_path:
                sys.meta_path.remove(self)
            for name in list(sys.modules):
                if name.startswith(self.namespace + '.') or name == self.namespace:
                    sys.modules.pop(name, None)
            self._modules.clear()
            self._spiders.clear()
            self._declared.clear()
        shutil.rmtree(directory, ignore_errors=True)
