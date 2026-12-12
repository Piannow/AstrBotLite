"""pycryptodomex 兼容垫片（1.7.426）：把 Cryptodome.* 映射到已内置的 Crypto.*。

pyzipper（加密 ZIP）依赖 pycryptodomex，而 App 内置的是 pycryptodome（模块名 Crypto），
两者 API 完全一致、只是包名不同。这里在导入时把常用子模块注册到 sys.modules，
让 ``from Cryptodome.Cipher import AES`` 之类的语句直接命中 Crypto 的实现。
"""

import importlib
import sys

# pyzipper 等库实际会用的子模块（按需扩充；不遍历整棵 Crypto，避免无谓导入）
_ALIASES = (
    "Cipher",
    "Cipher.AES",
    "Cipher.ARC4",
    "Cipher.ChaCha20",
    "Hash",
    "Hash.SHA256",
    "Protocol",
    "Protocol.KDF",
    "Random",
    "Util",
    "Util.Counter",
    "PublicKey",
)

for _name in _ALIASES:
    try:
        _mod = importlib.import_module("Crypto." + _name)
    except Exception:
        continue
    sys.modules["Cryptodome." + _name] = _mod
    _root = _name.split(".")[0]
    if "." not in _name:
        globals()[_root] = _mod

# 允许 import Cryptodome.Cipher.AES 后通过属性访问
for _root in ("Cipher", "Hash", "Protocol", "Random", "Util", "PublicKey"):
    _m = sys.modules.get("Cryptodome." + _root)
    if _m is not None:
        globals()[_root] = _m
