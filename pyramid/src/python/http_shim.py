#coding=utf-8
"""requests 缺失时的标准库兜底。

构建脚本排除了 Chaquopy requirements 安装任务，打包出的 requirements
为空，requests/lxml 等第三方库不在包里。app.py 与 base.spider 顶层
import requests 会直接失败，py 源整源变空（分类为空）。这里提供够用的
requests 子集：get/post/Session、Response.text/content/status_code/
headers/json，底层 urllib。
"""
import gzip
import json as _json
import ssl
import urllib.error
import urllib.parse
import urllib.request


class RequestException(Exception):
    pass


class _Cookies(dict):
    def set(self, key, value):
        self[key] = value


class Response:
    def __init__(self, status_code, headers, content):
        self.status_code = status_code
        self.headers = headers
        self.content = content
        self.encoding = 'utf-8'
        self.cookies = _Cookies()

    @property
    def text(self):
        return self.content.decode(self.encoding or 'utf-8', 'ignore')

    def json(self):
        return _json.loads(self.text)


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _request(method, url, params=None, data=None, json=None, headers=None,
             cookies=None, timeout=15, verify=True, stream=False,
             allow_redirects=True, **kwargs):
    if params:
        query = urllib.parse.urlencode(params, doseq=True)
        url += ('&' if '?' in url else '?') + query
    hdrs = dict(headers or {})
    hdrs.setdefault('User-Agent', 'Mozilla/5.0')
    hdrs.setdefault('Accept-Encoding', 'gzip')
    if cookies:
        items = cookies.items() if hasattr(cookies, 'items') else []
        cookie = '; '.join('%s=%s' % kv for kv in items)
        if cookie:
            hdrs.setdefault('Cookie', cookie)
    body = None
    if json is not None:
        body = _json.dumps(json, ensure_ascii=False).encode('utf-8')
        hdrs.setdefault('Content-Type', 'application/json')
    elif data is not None:
        if isinstance(data, dict):
            body = urllib.parse.urlencode(data, doseq=True).encode('utf-8')
            hdrs.setdefault('Content-Type', 'application/x-www-form-urlencoded')
        elif isinstance(data, str):
            body = data.encode('utf-8')
        else:
            body = data
    req = urllib.request.Request(url, data=body, headers=hdrs, method=method)
    handlers = []
    if not allow_redirects:
        handlers.append(_NoRedirect())
    if not verify:
        handlers.append(urllib.request.HTTPSHandler(
            context=ssl._create_unverified_context()))
    opener = urllib.request.build_opener(*handlers)
    try:
        with opener.open(req, timeout=timeout) as rsp:
            try:
                content = rsp.read()
            except Exception as e:
                content = getattr(e, 'partial', b'') or b''
                if not content:
                    raise
            status = rsp.status
            resp_headers = dict(rsp.headers.items())
    except urllib.error.HTTPError as e:
        content = e.read()
        status = e.code
        resp_headers = dict(e.headers.items()) if e.headers else {}
    except Exception as e:
        raise RequestException(str(e))
    if resp_headers.get('Content-Encoding', '').lower() == 'gzip' and content:
        try:
            content = gzip.decompress(content)
        except Exception:
            pass
    return Response(status, resp_headers, content)


class Session:
    def __init__(self):
        self.headers = {}
        self.cookies = _Cookies()

    def request(self, method, url, **kwargs):
        headers = dict(self.headers)
        headers.update(kwargs.pop('headers', None) or {})
        kwargs.setdefault('cookies', self.cookies)
        rsp = _request(method, url, headers=headers, **kwargs)
        set_cookie = rsp.headers.get('Set-Cookie', '')
        if set_cookie:
            pair = set_cookie.split(';', 1)[0].strip()
            if '=' in pair:
                k, v = pair.split('=', 1)
                self.cookies.set(k.strip(), v.strip())
        return rsp

    def get(self, url, **kwargs):
        return self.request('GET', url, **kwargs)

    def post(self, url, **kwargs):
        return self.request('POST', url, **kwargs)


class _Sessions:
    Session = Session


class _Exceptions:
    RequestException = RequestException


sessions = _Sessions()
exceptions = _Exceptions()


def get(url, **kwargs):
    return _request('GET', url, **kwargs)


def post(url, **kwargs):
    return _request('POST', url, **kwargs)


def request(method, url, **kwargs):
    return _request(method, url, **kwargs)
