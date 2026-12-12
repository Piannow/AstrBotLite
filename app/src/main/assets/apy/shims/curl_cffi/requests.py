"""curl_cffi.requests 的等价实现（1.7.426）。

同步侧直接用 requests（App 已内置 2.31.0），异步侧用 httpx（已内置 0.27.2）。
curl_cffi 专有参数在每一层入口统一剥离，避免 requests 报 unexpected keyword。
"""

import httpx
import requests as _rq

# curl_cffi 接受、requests/httpx 不认识的参数
_CURL_ONLY = (
    "impersonate",
    "impersonate_headers",
    "ja3",
    "akamai",
    "extra_fp",
    "http_version",
    "default_headers",
    "curl_options",
    "interface",
    "thread",
    "discard_cookies",
    "max_recv_speed",
    "debug",
)

Response = _rq.Response
RequestsError = _rq.RequestException


def _drop(kw: dict) -> dict:
    for k in _CURL_ONLY:
        kw.pop(k, None)
    return kw


class Session(_rq.Session):
    """requests.Session + 吞掉 curl_cffi 专有参数。"""

    def __init__(self, *args, **kwargs):
        _drop(kwargs)
        super().__init__(*args, **kwargs)

    def request(self, method, url, **kwargs):  # noqa: D401
        return super().request(method, url, **_drop(kwargs))


class AsyncSession:
    """httpx.AsyncClient 包装，接口对齐 curl_cffi.requests.AsyncSession。"""

    def __init__(self, *args, **kwargs):
        _drop(kwargs)
        proxies = kwargs.pop("proxies", None)
        if proxies and "proxy" not in kwargs:
            # httpx 0.27 只认单个 proxy；取 https 优先
            p = proxies.get("https") or proxies.get("http") if isinstance(proxies, dict) else None
            if p:
                kwargs["proxy"] = p
        kwargs.setdefault("follow_redirects", True)
        kwargs.setdefault("timeout", 30)
        self._client = httpx.AsyncClient(*args, **kwargs)

    @property
    def cookies(self):
        return self._client.cookies

    async def request(self, method, url, **kwargs):
        return await self._client.request(method, url, **_drop(kwargs))

    async def get(self, url, **kwargs):
        return await self.request("GET", url, **kwargs)

    async def post(self, url, **kwargs):
        return await self.request("POST", url, **kwargs)

    async def close(self):
        await self._client.aclose()

    async def __aenter__(self):
        return self

    async def __aexit__(self, exc_type, exc, tb):
        await self.close()


def request(method, url, **kwargs):
    return Session().request(method, url, **kwargs)


def get(url, **kwargs):
    return request("GET", url, **kwargs)


def post(url, **kwargs):
    return request("POST", url, **kwargs)
