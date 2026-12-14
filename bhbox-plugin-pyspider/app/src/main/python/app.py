"""Java 桥接层：Spider.java 经 callAttr 调用的全部入口。"""
import json
import os
import sys

import requests
from urllib.parse import quote, urlsplit

from runtime import Runtime
from pynet.net import JsAdapter, LocalAdapter, NetAdapter
from pynet.dialog import DialogAdapter

# SSL CA 由 Chaquopy 官方链路接管：java.android.initialize 的 initialize_ssl
# 懒触发会在首次 import ssl 时重写 SSLContext.set_default_verify_paths，
# 加载 files/chaquopy/cacert.pem，无需 Python 层兜底。
# stderr 已由官方 stream.initialize 转发到 logcat，Python 侧 print/logging 即可见。


# 按 py 落盘路径索引运行时（downloadPlugin 记 _declared 用；路径唯一即够）
_runtime_by_path = {}


def spider(cache, api, site_key='', net=None):
    sys.stderr.write('pyspider: load %s\n' % api)
    if api.startswith('file://'):
        parsed = urlsplit(api)
        api = ('//' + parsed.netloc + parsed.path) if parsed.netloc else parsed.path
        runtime = Runtime(cache, api)
    else:
        path = cache + '/' + os.path.basename(urlsplit(api).path)
        download(path, api, net)
        runtime = Runtime(cache, path)
    runtime.prepare()
    _runtime_by_path[os.path.join(cache, runtime.entry + '.py')] = runtime
    spider_obj = runtime.spider()
    sys.stderr.write('pyspider: loaded %s entry=%s\n' % (api, runtime.entry))
    return spider_obj


def download(path, api, net=None):
    if api.startswith('http'):
        content = read_remote(api, net)
        writeFile(path, content)
        return True
    else:
        writeFile(path, str.encode(api))
        return True


def read_remote(api, net=None):
    """远程源经宿主 Net 拉取（代理/DNS/UA/Cookie 统一走宿主网络栈，对齐 FM read_remote）。"""
    if net is None:
        r = redirect(api)
        if r.status_code == 200:
            return r.content
        raise RuntimeError('HTTP ' + str(r.status_code))
    # 原生 Net 无 reqParts 桥接方法，包 NetFacade 后走统一协议
    from java import jclass

    facade = jclass("bh.box.plugin.pyspider.NetFacade")(net)
    response = NetAdapter(facade).req(api, {'timeout': 10000, 'callTimeout': 10000, 'buffer': 3})
    if response.get('error'):
        raise RuntimeError(response['error'])
    if response['code'] == 404:
        raise RuntimeError('HTTP 404')
    if not 200 <= response['code'] < 300:
        raise RuntimeError('HTTP ' + str(response['code']))
    return response['content']


def writeFile(path, content):
    with open(path, 'wb') as f:
        f.write(content)


def redirect(url):
    rsp = requests.get(url, allow_redirects=False, verify=False)
    if 'Location' in rsp.headers:
        return redirect(rsp.headers['Location'])
    else:
        return rsp


def downloadPlugin(path, url, name=None):
    """Java getDependence 预下载链路：落盘并记入运行时 _declared，import 直接命中。"""
    writeFile(path, read_remote(url))
    if name:
        runtime = _runtime_by_path.get(path)
        if runtime is not None:
            runtime._declared.add(str(name).replace('/', '.'))


def str2json(content):
    return json.loads(content)


def getDependence(ru):
    return ru.getDependence()


def init(ru, extend):
    try:
        ru.setExtendInfo(extend)
    except AttributeError:
        pass
    ru.init(extend)


def bindNet(ru, net, user_agent=None, local=None, streams=None, js=None):
    """Java 侧 init 时注入宿主能力：net/userAgent/local/streams/js/dialog（对齐 FM bindNet 协议）。
    桥接适配器在 pynet 包（与既有 runtime.py 单文件模块同名冲突故改名）。"""
    ru.net = NetAdapter(net, user_agent, streams, js)
    ru.local = LocalAdapter(local)
    ru.js = JsAdapter(js)
    ru.dialog = DialogAdapter()
    ru.runtime.bind_helpers(ru)


def homeContent(ru, filter):
    result = ru.homeContent(filter)
    return json.dumps(result, ensure_ascii=False)


def homeVideoContent(ru):
    result = ru.homeVideoContent()
    return json.dumps(result, ensure_ascii=False)


def categoryContent(ru, tid, pg, filter, extend):
    result = ru.categoryContent(tid, pg, filter, str2json(extend))
    return json.dumps(result, ensure_ascii=False)


def detailContent(ru, array):
    result = ru.detailContent(str2json(array))
    return json.dumps(result, ensure_ascii=False)


def playerContent(vod, flag, id, vipFlags):
    player_dict = vod.playerContent(flag, id, str2json(vipFlags))
    if str(player_dict.get('parse')) == '1' and not player_dict.get('isVideo'):
        try:
            player_dict['isVideo'] = vod.isVideo()
        except AttributeError:
            pass
    if not player_dict.get('adRemove'):
        try:
            player_dict['adRemove'] = vod.adRemove()
        except AttributeError:
            pass

    # 有 adRemove参数并且不需要嗅探,并且地址以http开头.m3u8结尾 并且不是本地代理地址
    proxy_url = ''
    try:
        proxy_url = vod.getProxyUrl()
    except AttributeError:
        pass
    if player_dict.get('adRemove') and str(player_dict.get('parse')) == '0' \
            and str(player_dict.get('url')).startswith('http') and str(player_dict.get('url')).endswith('.m3u8') \
            and not str(player_dict.get('url')).startswith(proxy_url):
        # 删除字段并给url字段加代理
        adRemove = player_dict['adRemove']
        del player_dict['adRemove']
        player_dict['url'] = proxy_url + '&url=' + player_dict['url'] + f'&adRemove={quote(adRemove)}&name=1.m3u8'
    return json.dumps(player_dict, ensure_ascii=False)


def searchContent(ru, key, quick, pg="1"):
    result = None
    try:
        result = ru.searchContent(key, quick, pg)
    except TypeError as e:
        result = ru.searchContent(key, quick)
    return json.dumps(result, ensure_ascii=False)


def searchContentPage(ru, key, quick, pg="1"):
    result = ru.searchContentPage(key, quick, pg)
    return json.dumps(result, ensure_ascii=False)


def liveContent(ru, url):
    return ru.liveContent(url)


def localProxy(ru, param):
    value = ru.localProxy(str2json(param))
    # 字节流式响应体转 Java byte[]（bytes/bytearray 均可，对齐 FM proxy 入口）
    if isinstance(value, (list, tuple)) and len(value) > 2 and isinstance(value[2], (bytes, bytearray)):
        from java import jarray, jbyte

        value = list(value)
        value[2] = jarray(jbyte)(value[2])
    return value


def action(ru, action, value=None):
    result = ru.action(action, value)
    return json.dumps(result, ensure_ascii=False)


def destroy(ru):
    try:
        ru.destroy()
    except Exception:
        pass
    # 先关弹窗（阻塞中的 show 需要唤醒），再关源脚本的独立命名空间
    close_dialog(ru)
    try:
        ru.runtime.close()
        for path in [k for k, v in _runtime_by_path.items() if v is ru.runtime]:
            _runtime_by_path.pop(path, None)
        sys.stderr.write('pyspider: runtime closed\n')
    except Exception:
        pass


def close_dialog(ru):
    dialog = getattr(ru, 'dialog', None)
    if dialog is not None:
        try:
            dialog.close()
        except Exception:
            pass
