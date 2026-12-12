"""curl_cffi 兼容垫片（1.7.426）。

背景：AstrBot 插件 jmcomic 硬依赖 curl_cffi，但 curl_cffi 自带原生 curl 库，
Chaquopy 没有对应 Android wheel，无法打进 APK。

jmcomic 只用到两类调用：
  1) ``from curl_cffi import requests`` → ``requests.Session(...)`` / ``requests.get/post``
  2) ``from curl_cffi.requests import AsyncSession``
其中 curl_cffi 专有参数（impersonate/ja3 等）在 requests 里没有对应物，
垫片统一丢弃——TLS 指纹伪装丢失，但请求本身语义一致。
"""

from . import requests  # noqa: F401
from .requests import (  # noqa: F401
    AsyncSession,
    RequestsError,
    Response,
    Session,
)

__all__ = ["requests", "Response", "Session", "AsyncSession", "RequestsError"]
