# -*- coding: utf-8 -*-
"""
astralite_shim — AstrBotLite 统一 Python 环境的垫片（1.7.55 触发修复版）。

相对旧版的关键修复（对应“市场插件无法触发”实测）：
  A. zip 带顶层目录（如 astrbot_plugin_xxx-1.2.3/main.py）也能找到入口——
     依次尝试 根目录 main.py/plugin.py → 单层子目录 main.py/plugin.py；
  B. 模块级 @command/@filter.command 装饰的函数也会被收集进注册表
     （旧版只扫 @register 的类，模块级命令永远不触发）；
  C. async def 处理器：协程自动 await（旧版返回 coroutine 对象字符串）；
  D. 签名自适应调用（event/arg 两种习惯都试，取第一个不抛的）；
  E. 导入失败不再静默：result 带 import_errors，Kotlin 侧记日志；
  F. 更多 stub 模块（astrbot.filter / astrbot.api.event.filter / astrbot.core.base …）；
  G. dispatch 支持第 4 参数 configs_json：插件页保存的配置注入 context.config，
     插件内 context.get_plugin_config(...) 可读到真实配置。

调用约定：
  dispatch(ids_json, text, session, configs_json="") ->
      {"ok":"true","reply":...} / {"ok":"false","error":...,"import_errors":{pid:msg}}
"""

import asyncio
import base64
import concurrent.futures
import contextlib
import importlib
import importlib.util
import inspect
import json
import os
import queue
import re
import sys
import threading
import time
import traceback
import urllib.error
import urllib.parse
import urllib.request

# ---------------------------------------------------------------- 日志桥（1.7.105）
# 垫片/插件的 print 只进 logcat，App 日志查看器看不到（设备侧黑盒根因之一）。
# 所有输出同时进本队列，随 call_web_api/dispatch 响应带回，Kotlin 侧逐条落 Logs。
_PLUGIN_LOGS = []
_PLUGIN_LOGS_MAX = 200


def _capture_log(msg):
    try:
        _PLUGIN_LOGS.append(str(msg)[:400])
        if len(_PLUGIN_LOGS) > _PLUGIN_LOGS_MAX:
            del _PLUGIN_LOGS[:_PLUGIN_LOGS_MAX // 2]
    except Exception:
        pass


def _drain_logs_json():
    if not _PLUGIN_LOGS:
        return None
    out = list(_PLUGIN_LOGS)
    _PLUGIN_LOGS.clear()
    return out


_MISSING_ATTRS = set()
_MISSING_ATTR_BUDGET = [80]


def _note_missing_attr(name):
    """记录一次「插件访问了垫片未实现的属性」（桩对象会静默吞掉调用，文件就是这样丢的）。
    同一个名字只记一次，且最多 80 条，避免刷屏。"""
    try:
        if name in _MISSING_ATTRS or _MISSING_ATTR_BUDGET[0] <= 0:
            return
        _MISSING_ATTRS.add(name)
        _MISSING_ATTR_BUDGET[0] -= 1
        print("[astrbot-lite] [缺属性] %s" % name)
        _capture_log("[缺属性] %s（已用桩对象兜底，调用不会生效）" % name)
    except Exception:
        pass


def _format_import_error(tb_text):
    """把完整 traceback 压成可读摘要（1.7.296）：异常类型/消息 + 关键栈帧。

    旧版 import_error 用 traceback.format_exc(limit=3)，异常类名/消息正好落在
    Kotlin 侧 take(300) 之后被砍掉 → 日志只剩 4 行 importlib 内部帧，"缺哪个类"永远看不到。
    这里提取最后一行异常（ModuleNotFoundError/ImportError: cannot import name X）+ 插件与
    第三方文件的栈帧，过滤 importlib/frozen 噪音，既完整又不刷屏。
    """
    try:
        lines = (tb_text or "").splitlines()
        # 最后一条非 File 行 = 异常类型: 消息（chain 异常时取最深的那个，信息量最大）
        detail = ""
        for line in reversed(lines):
            s = line.strip()
            if s and not s.startswith("File "):
                detail = s
                break
        if not detail:
            return str(tb_text)[:1500]
        frames = []
        for line in lines:
            s = line.strip()
            if (s.startswith("File ")
                    and "<frozen" not in s
                    and "importlib" not in s
                    and "_bootstrap" not in s):
                frames.append(s)
        frames = frames[-8:]  # 只留最接近出错点的 8 帧
        return detail + (("\n" + "\n".join(frames)) if frames else "")
    except Exception:
        return str(tb_text)[:1500]


# ---------------------------------------------------------------- 全局注册表
_REGISTRY = {}          # pluginId -> {"main": module, "commands": {name: handler}, "aliases": {alias: name}, "import_error": str}
_LOADED = set()         # 已成功导入的 pluginId

# ---------------------------------------------------------------- 日志 & 事件 stub
class _Logger:
    def _p(self, m, *a):
        try:
            text = m if not a else (str(m) + " " + " ".join(str(x) for x in a))
            print("[astrbot-lite]", text)
            _capture_log(text)  # 1.7.105 日志桥：进 App 日志查看器
        except Exception:
            pass
    def info(self, *a, **k): self._p(*a)
    def error(self, *a, **k): self._p(*a)
    def warning(self, *a, **k): self._p(*a)
    def warn(self, *a, **k): self._p(*a)
    def debug(self, *a, **k): self._p(*a)
    def critical(self, *a, **k): self._p(*a)
    def fatal(self, *a, **k): self._p(*a)

    def exception(self, msg="", *a, **k):
        """1.7.321：插件常用 logger.exception() 记录捕获到的异常。
        旧版没有该方法 → AttributeError 反而盖住真实错误（bili 播放器登录实测），
        这里把当前异常栈一并写进日志。"""
        try:
            import traceback
            detail = traceback.format_exc()
            text = str(msg)
            if detail and "NoneType: None" not in detail:
                text = (text + "\n" + detail) if text else detail
            self._p(text)
        except Exception:
            self._p(msg, *a)

    def setLevel(self, *a, **k):
        return None

    def getEffectiveLevel(self, *a, **k):
        return 20  # logging.INFO

logger = _Logger()

class _Sender:
    def __init__(self, name="user", sid=0):
        # 1.7.314：真实 QQ openid / 昵称（旧版恒为 0，插件 get_sender_id() 拿不到人，
        # 签到、按用户存档类插件直接报「无法识别用户 ID」）
        self.id = sid
        self.user_id = sid
        self.name = name
        self.member_card = name
        self.card = name
        self.nickname = name

class _Session:
    def __init__(self, sid, jid=0, is_group=False):
        self.id = jid or 0
        self.name = sid
        self.is_group = bool(is_group)
        self.group_id = self.id if self.is_group else 0
        self.group_name = sid if self.is_group else ""

class _MessageObj:
    """官方 event.message_obj 的最小可用形态：sender / group / raw_message / message_id"""
    def __init__(self, text, sender, session, msg_id="", raw=None):
        self.message = [text] if text else []
        self.message_str = text
        self.sender = sender
        self.group = session if getattr(session, "is_group", False) else None
        self.raw_message = raw if isinstance(raw, dict) else {}
        self.message_id = msg_id
        self.self_id = 0

class _Event:
    """最小事件对象：兼容 event.message/pure_str/unified_msg_origin 等常见属性。
    1.7.314：支持 payload（发送者/群/消息 id/平台/原始字段）——由 Kotlin 侧随分发传入。"""
    def __init__(self, text, sender="user", session="", payload=None):
        payload = payload if isinstance(payload, dict) else {}
        is_group = bool(payload.get("is_group"))
        sender_id = payload.get("sender_id") or 0
        sender_name = str(payload.get("sender_name") or sender or "user")
        group_id = payload.get("group_id") or 0
        session_id = payload.get("session_id") or (group_id if is_group else sender_id) or 0
        self.message = text
        self.text = text
        self.raw_message = text
        self.pure_str = text
        self.message_str = text
        self.sender = _Sender(sender_name, sender_id)
        self.session = _Session(session, session_id, is_group)
        self.message_obj = _MessageObj(
            text, self.sender, self.session,
            str(payload.get("message_id") or ""),
            payload.get("raw"),
        )
        self.unified_msg_origin = str(payload.get("umo") or session or "astrbot_lite")
        self.platform = str(payload.get("platform") or "qq_official")
        self.images = []
        self.image_urls = []
        self.reply_msg_id = ""
        self.is_admin = bool(payload.get("is_admin"))
        self.msg_id = str(payload.get("message_id") or "")
        self._stopped = False
        # 1.7.322：aiocqhttp 插件常用 event.bot.call_action（登录信息/群列表/发消息）
        self.bot = _BotFacade()
        # 1.7.298：插件主动调用 event.send() 的内容暂存这里，dispatch 结束统一兜底回复，
        # 避免旧版空实现把主动发送的消息静默丢弃（"能加载但没反应"的黑盒）。
        self._pending_sends = []
        # 1.7.429：event.send() 走兜底路径时暂存的富媒体段落（文件/图片等）。
        # 旧版兜底只拼文字，插件主动发文件在测试台或主动通道失败时会整条丢失。
        self._pending_parts = []
        # 1.7.437：已实时推送的进度条数。必须在这里显式初始化：
        # _Event.__getattr__ 会给任何不存在的属性返回一个桩对象，
        # getattr(ev, "_streamed_count", 0) 拿到的不是 0 而是桩，int() 直接 TypeError。
        self._streamed_count = 0
        # 原始字段字典（event.get 优先从这里取，如 post_type/message_type）
        raw_payload = payload.get("raw")
        self.raw = raw_payload if isinstance(raw_payload, dict) else {}

    def get(self, key, default=None, *a, **k):
        """1.7.256 修复：原来恒返回 None，插件里 event.get("post_type") 之类分支全部静默失灵。
        先查 raw_message 原始字典，再按常见字段推导，最后回落到 default。"""
        raw = getattr(self, "raw", None) or {}
        if key in raw:
            return raw.get(key)
        if key == "post_type":
            return "message"
        if key == "message_type":
            return "group" if getattr(self.session, "is_group", False) else "private"
        if key in ("self_id", "bot_id"):
            return 0
        if key == "user_id":
            return getattr(self.sender, "id", 0)
        if key == "group_id":
            return getattr(self.session, "id", 0) if getattr(self.session, "is_group", False) else 0
        if key == "message":
            return self.text
        if key == "raw_message":
            return self.raw_message
        if key == "sender":
            return self.sender
        if key == "time":
            return int(time.time())
        return default

    # ---- 结果构造（event.plain_result / chain_result，插件回复出口） ----
    def plain_result(self, text, *a, **k):
        return _Result("text", str(text))

    def chain_result(self, chain, *a, **k):
        """消息链：拆出文本 / 图片 / 语音 / 视频 / 文件 / 按钮行（ActionRow）。
        1.7.322：同时产出 parts（统一富媒体协议），Kotlin 侧按真实类型发送，
        不再把图片/语音统一降级成「🔗 url」文本。"""
        texts, images, rows, parts = [], [], [], []
        try:
            logger.info("[chain_result] 组件=%s" % [type(x).__name__ for x in (chain or [])])
            for item in (chain or []):
                _component_parts(item, parts, rows)
            for p in parts:
                if p.get("type") == "text" and p.get("text"):
                    texts.append(p["text"])
                elif p.get("type") in ("image", "record", "video", "file"):
                    u = p.get("url") or p.get("path") or p.get("b64") or ""
                    if u:
                        images.append(u)
            return _Result("chain", {
                "text": "".join(texts),
                "images": images,
                "rows": rows[:5],
                "parts": parts,
            })
        except Exception:
            return _Result("text", str(chain))

    def stop_event(self, *a, **k):
        self._stopped = True

    def is_stopped(self):
        return self._stopped

    # ---- 常用读取 ----
    def get_message_str(self, *a, **k):
        return str(self.text or "")

    def get_plain_str(self, *a, **k):
        return str(self.text or "")

    def get_sender_id(self, *a, **k):
        return getattr(self.sender, "id", 0)

    def get_sender_name(self, *a, **k):
        s = getattr(self, "sender", None)
        return str(getattr(s, "nickname", "") or getattr(s, "name", "") or "")

    def get_group_id(self, *a, **k):
        return getattr(self.session, "id", 0) if getattr(self.session, "is_group", False) else ""

    def get_session_id(self, *a, **k):
        return getattr(self.session, "id", 0)

    def get_platform_name(self, *a, **k):
        return str(getattr(self, "platform", "") or "")

    def get_platform_id(self, *a, **k):
        return str(getattr(self, "platform", "") or "")

    def get_message_type(self, *a, **k):
        return "group" if getattr(self.session, "is_group", False) else "private"

    def get_message_obj(self, *a, **k):
        return self.message_obj

    def get_messages(self, *a, **k):
        return []

    def get_at(self, *a, **k):
        return []

    async def send(self, *a, **k):
        """event.send(...)：优先走主动消息通道（Kotlin PyBridge），失败再并入本轮回复。

        1.7.322：旧版一律暂存成本轮回复，插件主动发图/语音时会被降级成文字；
        现在先尝试真实发送（与 context.send_message 同一通道），失败才兜底。
        """
        try:
            src = a[0] if a else k.get("message_chain")
            parts = _chain_parts(src)
            key = _session_to_key(getattr(self, "unified_msg_origin", "") or self.session)
            # 1.7.439：诊断——插件主动发东西时，parts 到底是什么（文件段落丢失只能靠这行定位）
            logger.info("[event.send] 组件=%s key=%s" % (
                [p.get("type") for p in (parts or [])], key or "(空)"))
            if parts and key and _java_send_parts(key, parts):
                _capture_log("[event.send] 已通过主动通道发送 %d 个 part" % len(parts))
                return None
            reply, rows, _parts = _split_result(src)
            logger.info("[event.send] 解析结果: 文本=%r 富媒体=%s" % (
                (reply or "")[:60], [p.get("type") for p in (_parts or [])]))
            if reply:
                # 1.7.435：进度文本实时推送（测试台进控制台 / 真实环境发 QQ），
                # 否则插件的「下载中 x/y」要等整个命令结束才一次性出现
                if not _java_notify_text(self, reply):
                    self._pending_sends.append(reply)
                for r in (rows or []):
                    self._pending_sends.append(str(r))
                _capture_log("[event.send] " + reply[:200])
            # 1.7.429：主动通道没送出去时，富媒体段落不能丢——暂存后并入本轮回复
            for _p in (_parts or []):
                if _p.get("type") in ("image", "record", "video", "file"):
                    self._pending_parts.append(_p)
                    logger.info("[event.send] 富媒体段落转入本轮回复: %s" % _p.get("type"))
        except Exception:
            logger.warning("[event.send] 异常: %s" % traceback.format_exc(limit=3))
        return None

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        # 1.7.440：诊断——插件调用本垫片没实现的事件方法时会被桩对象静默吞掉
        # （JM-Cosmos 发送产物 zip 就是这样丢的）。把缺失的属性名打出来，一眼定位。
        if not n.startswith("_"):
            _note_missing_attr("event." + n)
        return _any_stub_type("event." + n)

class _Result:
    def __init__(self, kind, payload):
        self.kind = kind
        self.payload = payload

def plain_result(text, *a, **k):
    return _Result("text", text)

def image_result(url, *a, **k):
    return _Result("image", url)

class _AgentFacade:
    """ctx.agent（AstrBot 4.30+ 新 Agent 运行时）。
    Lite 没有可复用的 Agent turn，这里提供可调用占位：插件调用 ctx.agent.run_turn()
    不会 AttributeError/中断整条消息，只是不产生额外回复。"""
    def run_turn(self, *a, **k):
        return None
    async def run_turn_async(self, *a, **k):
        return None
    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return lambda *a, **k: None


class _DecisionFacade:
    """context.decision：决策服务占位（少数插件读取；调用返回 None 不阻塞）。"""
    async def decide(self, *a, **k):
        return None

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("decision." + n)

# 1.7.318：Lite 本机 App 用户即管理员（无 dashboard 登录）。
# 插件（记忆面板）用 request.username == context.get_config().dashboard.username
# 判断面板管理员；两处必须给同一个值，否则写接口/诊断接口恒 403。
_LITE_ADMIN_USER = "astrbot"

# 1.7.322：机器人自身 ID / 平台名（Kotlin 侧可选注入；未注入时 get_self_id 返回空串）
_BOT_IDENTITY = {"self_id": "", "platform": "qq_official"}


def set_bot_identity(self_id="", platform="qq_official"):
    """Kotlin 侧注入机器人账号信息（插件 get_self_id / get_login_info 用）。"""
    try:
        _BOT_IDENTITY["self_id"] = str(self_id or "")
        _BOT_IDENTITY["platform"] = str(platform or "qq_official")
        return "true"
    except Exception:
        return "false"


# ---------------------------------------------------------------- 1.7.322 Context API 门面
# 背景：市场 Top1000 中 provider 系列 183+ 插件、send_message 256 插件、get_all_stars 39 插件。
# 旧版 _PluginCtx 只有 get_config/register_web_api/add_llm_tools/llm_generate，
# 插件一调用就 AttributeError（或落到万能 stub 的假对象上静默失效）。这里按官方 Context 语义补齐。

class _AwaitableSelf:
    """让同步返回的门面对象也能被 await：
    不同 AstrBot 版本里同名 API 可能 sync/async 混用，插件写 `await ctx.get_db()`
    或 `await provider_manager.get_provider_by_id(...)` 时不应直接 TypeError。"""
    def __await__(self):
        if False:
            yield
        return self


class _ProviderMeta:
    """provider.meta() 返回值：插件主要读 id / name / model / type。"""
    def __init__(self, pid, model):
        self.id = pid
        self.name = "AstrBotLite AI"
        self.model = str(model or "")
        self.provider_type = "chat_completion"
        self.type = "openai_chat_completion"

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return None


class _ProviderFacade(_AwaitableSelf):
    """Lite 的单一聊天 Provider：把 text_chat 映射到 App 配置的 OpenAI 兼容接口。
    多 provider 选择在 Lite 无意义（只有一个 AI 池配置），任何 provider_id 都映射到它。"""

    def __init__(self, pid="astrbot_lite_chat"):
        self._pid = str(pid or "astrbot_lite_chat")

    def meta(self):
        return _ProviderMeta(self._pid, _AI_BRIDGE.get("model"))

    def get_model(self):
        return str(_AI_BRIDGE.get("model") or "")

    def get_models(self):
        m = self.get_model()
        return [m] if m else []

    @property
    def provider_config(self):
        return {
            "id": self._pid,
            "type": "openai_chat_completion",
            "provider": "openai",
            "model": self.get_model(),
            "api_base": str(_AI_BRIDGE.get("baseUrl") or ""),
            "key": [_AI_BRIDGE.get("apiKey")] if _AI_BRIDGE.get("apiKey") else [],
        }

    async def text_chat(self, prompt=None, session_id=None, image_urls=None,
                        func_tool=None, contexts=None, system_prompt=None, **kwargs):
        """官方 Provider.text_chat 签名；func_tool/tools 透传给 AI 桥（不自动执行工具）。"""
        if func_tool is not None and "tools" not in kwargs:
            try:
                kwargs["tools"] = func_tool
            except Exception:
                pass
        return await _llm_generate_impl(
            prompt=prompt,
            image_urls=image_urls,
            contexts=contexts,
            system_prompt=system_prompt,
            **kwargs,
        )

    async def text_chat_stream(self, *a, **k):
        """流式接口降级为一次性返回（插件通常 async for / 取 completion_text）。"""
        resp = await self.text_chat(*a, **k)

        async def _gen():
            yield resp
        return _gen()

    async def get_audio(self, text, *a, **k):
        raise RuntimeError("本地版未配置 TTS 提供商")

    def test(self, *a, **k):
        return bool(_provider_enabled())

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return lambda *a, **k: None


def _provider_enabled():
    return bool(_AI_BRIDGE.get("enabled") and _AI_BRIDGE.get("baseUrl") and _AI_BRIDGE.get("model"))


class _ProviderManagerFacade(_AwaitableSelf):
    """context.provider_manager：旧插件直接访问 provider_insts / llm_tools。"""
    @property
    def provider_insts(self):
        return [_ProviderFacade()] if _provider_enabled() else []

    @property
    def tts_provider_insts(self):
        return []

    @property
    def embedding_provider_insts(self):
        return []

    @property
    def stt_provider_insts(self):
        return []

    @property
    def rerank_provider_insts(self):
        return []

    @property
    def llm_tools(self):
        return _LLM_TOOL_MANAGER

    @property
    def inst_map(self):
        return {p.meta().id: p for p in self.provider_insts}

    def get_using_provider(self, provider_type=None, umo=None, *a, **k):
        return _ProviderFacade()

    def get_provider_by_id(self, provider_id):
        return _ProviderFacade(provider_id)

PROVIDER_MANAGER = _ProviderManagerFacade()


class _PlatformMeta:
    def __init__(self, platform_id=None):
        self.id = str(platform_id or "qq_official")
        self.name = _BOT_IDENTITY.get("platform") or "qq_official"
        self.platform_type = self.name
        self.adapter_name = self.name
        self.description = "AstrBotLite 本机 QQ 官方机器人"

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return None


class _PlatformClientFacade(_AwaitableSelf):
    """platform.get_client()：aiocqhttp 插件常用 call_action，这里映射常见动作到本机发送通道。"""
    def __init__(self, platform_id=None):
        self.platform = _PlatformFacade(platform_id)
        self.api = self

    async def call_action(self, action, **params):
        return await _bot_call_action(action, params)

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("platform_client." + n)


class _PlatformFacade(_AwaitableSelf):
    def __init__(self, platform_id=None):
        self._pid = str(platform_id or "qq_official")

    def meta(self):
        return _PlatformMeta(self._pid)

    def get_client(self, *a, **k):
        return _PlatformClientFacade(self._pid)

    @property
    def client(self):
        return _PlatformClientFacade(self._pid)

    async def send_by_session(self, session, message_chain, *a, **k):
        key = _session_to_key(session)
        parts = _chain_parts(message_chain)
        logger.info("[send] platform.send_by_session key=%s 组件=%s" % (
            key or "(空)", [p.get("type") for p in (parts or [])]))
        if key and parts and _java_send_parts(key, parts):
            return True
        # 1.7.443：主动通道不可用（测试台/未连接）时旧版直接返回 False，
        # 插件发出的文件/图片静默消失（JM-Cosmos 的产物 zip 就走这里）。
        _fallback_deliver(key, parts)
        return False

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("platform." + n)


class _PlatformManagerFacade(_AwaitableSelf):
    @property
    def platform_insts(self):
        return [_PlatformFacade()]

    def get_insts(self, *a, **k):
        return self.platform_insts

    def get_platform_by_platform_id(self, platform_id):
        return _PlatformFacade(platform_id)

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("platform_manager." + n)

PLATFORM_MANAGER = _PlatformManagerFacade()


class _StarMetadataObj:
    """StarMetadata 轻量真实对象（官方字段 + 常用便利字段）。"""
    def __init__(self, pid, meta, inst):
        self.name = str(meta.get("name") or pid)
        self.author = str(meta.get("author") or "")
        self.desc = str(meta.get("desc") or "")
        self.version = str(meta.get("version") or "0.0.0")
        self.display_name = str(meta.get("display_name") or self.name)
        self.activated = True
        self.reserved = False
        self.module_path = str(pid)
        self.root_dir_name = str(pid)
        self.star_cls_type = type(inst) if inst is not None else None
        self.star_cls = inst
        self.module = (_REGISTRY.get(pid) or {}).get("main")
        self.config = getattr(inst, "config", None)
        self.astrbot_version = str(meta.get("astrbot_version") or "")

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return None


_STAR_META_CACHE = {}


def _read_plugin_metadata(pid):
    """读 metadata.yaml（无 PyYAML 时用极简 key: value 解析），返回 dict。"""
    reg = _REGISTRY.get(pid) or {}
    meta = dict(reg.get("meta") or {})
    if meta.get("name"):
        return meta
    root = str(reg.get("_root") or "")
    if not root:
        return meta
    path = os.path.join(root, "metadata.yaml")
    if not os.path.isfile(path):
        try:
            for c in os.listdir(root):
                p = os.path.join(root, c, "metadata.yaml")
                if os.path.isfile(p):
                    path = p
                    break
        except Exception:
            pass
    if not os.path.isfile(path):
        return meta
    try:
        txt = open(path, "r", encoding="utf-8", errors="ignore").read()
    except Exception:
        return meta
    try:
        import yaml
        d = yaml.safe_load(txt) or {}
        if isinstance(d, dict):
            for k in ("name", "author", "desc", "version", "display_name", "astrbot_version"):
                if d.get(k) is not None:
                    meta[k] = str(d.get(k))
            return meta
    except Exception:
        pass
    for line in txt.splitlines():
        if ":" not in line or line.strip().startswith("#"):
            continue
        k, v = line.split(":", 1)
        k = k.strip()
        if k in ("name", "author", "desc", "version", "display_name", "astrbot_version"):
            meta[k] = v.strip().strip("'\"")
    return meta


def _star_meta(pid):
    """按 pid（或插件名/显示名）取 StarMetadata；未加载返回 None。"""
    if pid in _STAR_META_CACHE:
        return _STAR_META_CACHE[pid]
    reg = _REGISTRY.get(pid)
    if reg is None:
        # 按 name / display_name 匹配
        for p in list(_REGISTRY.keys()):
            m = _read_plugin_metadata(p)
            if str(pid) in (p, m.get("name"), m.get("display_name")):
                pid = p
                reg = _REGISTRY.get(pid)
                break
    if reg is None:
        return None
    meta = _read_plugin_metadata(pid)
    obj = _StarMetadataObj(pid, meta, reg.get("inst"))
    _STAR_META_CACHE[pid] = obj
    return obj


class _StarManagerFacade(_AwaitableSelf):
    """context._star_manager：插件管理器的常用读取接口。"""
    def get_plugin(self, name):
        obj = _star_meta(name)
        return (obj.module, obj, obj.config) if obj is not None else None

    def get_all(self):
        return [_star_meta(p) for p in list(_REGISTRY.keys())]

    async def reload(self, *a, **k):
        return None

    async def terminate_plugin(self, *a, **k):
        return None

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("star_manager." + n)

STAR_MANAGER = _StarManagerFacade()


_DEFAULT_PERSONA = {
    "name": "default",
    "prompt": "",
    "system_prompt": "",
    "begin_dialogs": [],
    "mood_imitation_dialogs": [],
    "tools": None,
    "skills": None,
}


class _PersonaObj:
    """AstrBot Persona（DB 对象）最小兼容：插件主要读 persona_id/system_prompt/begin_dialogs。"""

    def __init__(self, d):
        self.persona_id = str(d.get("persona_id") or d.get("name") or "")
        self.name = str(d.get("name") or self.persona_id)
        self.system_prompt = str(d.get("system_prompt") or "")
        self.begin_dialogs = list(d.get("begin_dialogs") or [])
        self.description = str(d.get("description") or "")
        self.avatar = str(d.get("avatar") or "")
        self.created_at = d.get("created_at") or 0
        self.tools = None
        self.skills = None
        self.custom_error_message = None

    def __getitem__(self, k):
        return getattr(self, k)

    def get(self, k, default=None):
        return getattr(self, k, default)


def _persona_bridge():
    return _py_bridge()


def _persona_list_raw():
    b = _persona_bridge()
    if not b:
        return []
    try:
        return json.loads(b.personaListJson() or "[]")
    except Exception:
        return []


def _persona_v3(d):
    name = str(d.get("name") or d.get("persona_id") or "")
    prompt = str(d.get("system_prompt") or d.get("prompt") or "")
    return {
        "name": name,
        "persona_id": name,
        "prompt": prompt,
        "system_prompt": prompt,
        "begin_dialogs": list(d.get("begin_dialogs") or []),
        "mood_imitation_dialogs": [],
        "tools": None,
        "skills": None,
    }


class _PersonaManagerFacade(_AwaitableSelf):
    """persona_manager 桥（1.7.337）：插件生成/覆盖/删除人设卡会真正落到 App 人设卡目录。"""

    @property
    def personas(self):
        return [_PersonaObj(d) for d in _persona_list_raw()]

    @property
    def personas_v3(self):
        return [_persona_v3(d) for d in _persona_list_raw()]

    @property
    def selected_default_persona_v3(self):
        return self._active_v3()

    @staticmethod
    def _active_v3():
        b = _persona_bridge()
        if b:
            try:
                s = b.personaActiveJson() or ""
                d = json.loads(s) if s else {}
                if d:
                    return _persona_v3(d)
            except Exception:
                pass
        return dict(_DEFAULT_PERSONA)

    def _get_raw(self, persona_id):
        b = _persona_bridge()
        if not b:
            return None
        try:
            s = b.personaGetJson(str(persona_id)) or ""
            return json.loads(s) if s else None
        except Exception:
            return None

    async def get_default_persona_v3(self, umo=None, *a, **k):
        return self._active_v3()

    async def resolve_selected_persona(self, *, umo=None, platform_name="", **k):
        v3 = self._active_v3()
        return (v3.get("name"), v3, False)

    def get_persona_v3_by_id(self, persona_id=None):
        if not persona_id:
            return None
        d = self._get_raw(str(persona_id))
        return _persona_v3(d) if d else None

    async def get_persona(self, persona_id):
        d = self._get_raw(str(persona_id))
        if not d:
            raise ValueError("Persona with ID %s does not exist." % persona_id)
        return _PersonaObj(d)

    async def get_all_personas(self, *a, **k):
        return self.personas

    async def create_persona(self, persona_id, system_prompt, begin_dialogs=None, *a, **k):
        b = _persona_bridge()
        if not b:
            raise RuntimeError("persona bridge unavailable")
        s = b.personaCreate(
            str(persona_id),
            str(system_prompt or ""),
            json.dumps(begin_dialogs or [], ensure_ascii=False),
        )
        if not s:
            raise ValueError("Persona %s already exists or is reserved." % persona_id)
        return _PersonaObj(json.loads(s))

    async def update_persona(self, persona_id, system_prompt=None, begin_dialogs=None, *a, **k):
        b = _persona_bridge()
        if not b:
            raise RuntimeError("persona bridge unavailable")
        ok = b.personaUpdate(
            str(persona_id),
            str(system_prompt or ""),
            json.dumps(begin_dialogs or [], ensure_ascii=False),
        )
        if not ok:
            raise ValueError("Persona with ID %s does not exist." % persona_id)
        d = self._get_raw(str(persona_id))
        return _PersonaObj(d) if d else None

    async def delete_persona(self, persona_id):
        b = _persona_bridge()
        if not b:
            raise RuntimeError("persona bridge unavailable")
        if not b.personaDelete(str(persona_id)):
            raise ValueError("Persona with ID %s does not exist or cannot be deleted." % persona_id)

    def get_v3_persona_data(self, *a, **k):
        raws = _persona_list_raw()
        return ([dict(r) for r in raws], [_persona_v3(r) for r in raws], self._active_v3())

    def get_folder_tree(self, *a, **k):
        return []

    async def get_personas_by_folder(self, folder_id=None, *a, **k):
        return self.personas

    async def move_persona_to_folder(self, persona_id, folder_id=None, *a, **k):
        return await self.get_persona(persona_id)

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("persona_manager." + n)

PERSONA_MANAGER = _PersonaManagerFacade()


# ---- 会话存储（轻量 JSON 持久化；插件读写本地历史不崩，且能跨重启保留）----
_CONV_LOCK = threading.Lock()
_CONV_STORE = None


def _conv_store():
    global _CONV_STORE
    if _CONV_STORE is not None:
        return _CONV_STORE
    try:
        path = _lite_path("data", "lite_conversations.json")
        os.makedirs(os.path.dirname(path), exist_ok=True)
        if os.path.isfile(path):
            _CONV_STORE = json.load(open(path, "r", encoding="utf-8"))
        else:
            _CONV_STORE = {}
    except Exception:
        _CONV_STORE = {}
    return _CONV_STORE


def _conv_save():
    try:
        path = _lite_path("data", "lite_conversations.json")
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as f:
            json.dump(_conv_store(), f, ensure_ascii=False)
    except Exception:
        pass


class _ConversationObj:
    def __init__(self, umo, cid, data):
        self.umo = umo
        self.cid = cid
        self.conversation_id = cid
        self.title = str(data.get("title") or "")
        self.persona_id = data.get("persona_id")
        self.history = str(data.get("history") or "[]")
        self.content = data.get("content") or []
        self.created_at = data.get("created_at") or int(time.time())
        self.updated_at = data.get("updated_at") or int(time.time())
        self.token_usage = 0


class _ConversationManagerFacade(_AwaitableSelf):
    """conversation_manager / conversations：按 umo+cid 存历史（JSON 字符串，官方语义）。"""
    def _bucket(self, umo):
        store = _conv_store()
        return store.setdefault(str(umo), {"current": None, "items": {}})

    async def get_curr_conversation_id(self, unified_msg_origin):
        with _CONV_LOCK:
            return self._bucket(unified_msg_origin).get("current")

    async def get_conversation(self, unified_msg_origin, conversation_id=None,
                               create_if_not_exists=False, *a, **k):
        with _CONV_LOCK:
            b = self._bucket(unified_msg_origin)
            cid = conversation_id or b.get("current")
            if not cid and create_if_not_exists:
                cid = "lite-" + str(int(time.time() * 1000))
                b["items"][cid] = {"title": "", "history": "[]", "content": []}
                b["current"] = cid
                _conv_save()
            data = (b.get("items") or {}).get(cid) if cid else None
            return _ConversationObj(unified_msg_origin, cid, data) if data else None

    async def new_conversation(self, unified_msg_origin, platform_id=None, content=None,
                               title=None, persona_id=None, *a, **k):
        with _CONV_LOCK:
            b = self._bucket(unified_msg_origin)
            cid = "lite-" + str(int(time.time() * 1000))
            b["items"][cid] = {
                "title": str(title or ""),
                "persona_id": persona_id,
                "history": json.dumps(content or [], ensure_ascii=False),
                "content": content or [],
                "created_at": int(time.time()),
                "updated_at": int(time.time()),
            }
            b["current"] = cid
            _conv_save()
            return cid

    async def update_conversation(self, unified_msg_origin, conversation_id=None, **kwargs):
        with _CONV_LOCK:
            b = self._bucket(unified_msg_origin)
            cid = conversation_id or b.get("current")
            if not cid:
                return None
            item = b["items"].setdefault(cid, {"title": "", "history": "[]", "content": []})
            for k in ("title", "persona_id", "history", "content"):
                if k in kwargs and kwargs[k] is not None:
                    item[k] = kwargs[k]
            item["updated_at"] = int(time.time())
            _conv_save()
            return _ConversationObj(unified_msg_origin, cid, item)

    async def update_conversation_persona_id(self, unified_msg_origin, persona_id, conversation_id=None):
        return await self.update_conversation(unified_msg_origin, conversation_id, persona_id=persona_id)

    async def update_conversation_title(self, unified_msg_origin, title, conversation_id=None):
        return await self.update_conversation(unified_msg_origin, conversation_id, title=title)

    async def add_message_pair(self, conversation_id, user_message, assistant_message, *a, **k):
        """按 cid 找到会话并追加一对消息；找不到时静默返回。"""
        with _CONV_LOCK:
            store = _conv_store()
            for umo, b in store.items():
                item = (b.get("items") or {}).get(conversation_id)
                if item is None:
                    continue
                try:
                    hist = json.loads(item.get("history") or "[]")
                except Exception:
                    hist = []
                for m in (user_message, assistant_message):
                    if m is None:
                        continue
                    if isinstance(m, dict):
                        hist.append(m)
                    else:
                        hist.append({"role": getattr(m, "role", "user"), "content": str(m)})
                item["history"] = json.dumps(hist, ensure_ascii=False)
                item["updated_at"] = int(time.time())
                _conv_save()
                return True
        return False

    async def switch_conversation(self, unified_msg_origin, conversation_id):
        with _CONV_LOCK:
            self._bucket(unified_msg_origin)["current"] = conversation_id
            _conv_save()
        return None

    async def delete_conversation(self, unified_msg_origin, conversation_id=None):
        with _CONV_LOCK:
            b = self._bucket(unified_msg_origin)
            cid = conversation_id or b.get("current")
            b["items"].pop(cid, None)
            if b.get("current") == cid:
                b["current"] = None
            _conv_save()

    async def delete_conversations_by_user_id(self, unified_msg_origin):
        with _CONV_LOCK:
            _conv_store().pop(unified_msg_origin, None)
            _conv_save()

    async def get_conversations(self, *a, **k):
        return []

    async def get_filtered_conversations(self, *a, **k):
        return [], 0

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("conversation_manager." + n)

CONVERSATION_MANAGER = _ConversationManagerFacade()


class _MessageHistoryManagerFacade(_AwaitableSelf):
    def __init__(self):
        self._rows = []

    async def insert(self, *a, **k):
        self._rows.append(k or (a[0] if a else None))
        return None

    async def get(self, *a, **k):
        return []

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("message_history_manager." + n)

MESSAGE_HISTORY_MANAGER = _MessageHistoryManagerFacade()


class _KbManagerFacade(_AwaitableSelf):
    kb_insts = []

    async def get_kb_by_name(self, *a, **k):
        return None

    async def create_kb(self, *a, **k):
        return None

    async def update_kb(self, *a, **k):
        return None

    async def delete_kb(self, *a, **k):
        return None

    async def load_kbs(self, *a, **k):
        return []

    def list_kbs(self, *a, **k):
        return []

    async def retrieve(self, *a, **k):
        return []

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("kb_manager." + n)

KB_MANAGER = _KbManagerFacade()


class _CronManagerFacade(_AwaitableSelf):
    jobs = []

    async def list_jobs(self, *a, **k):
        return []

    async def add_active_job(self, *a, **k):
        return None

    async def add_basic_job(self, *a, **k):
        return None

    async def update_job(self, *a, **k):
        return None

    async def delete_job(self, *a, **k):
        return None

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("cron_manager." + n)

CRON_MANAGER = _CronManagerFacade()


class _DbResultFacade:
    """SQLAlchemy Result 的最小空实现：插件查不到数据但不崩。"""
    def all(self):
        return []

    def first(self):
        return None

    def one_or_none(self):
        return None

    def scalars(self):
        return self

    def scalar(self):
        return None

    def fetchall(self):
        return []

    def __iter__(self):
        return iter(())


class _DbSessionFacade:
    async def execute(self, *a, **k):
        return _DbResultFacade()

    async def scalar(self, *a, **k):
        return None

    async def commit(self, *a, **k):
        return None

    async def rollback(self, *a, **k):
        return None

    async def close(self, *a, **k):
        return None

    async def connection(self, *a, **k):
        return self

    async def run_sync(self, *a, **k):
        return None

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("db_session." + n)


class _DbFacade(_AwaitableSelf):
    """context.get_db()：提供 async with db.get_db() as session；空结果集，不阻塞插件。"""
    @contextlib.asynccontextmanager
    async def get_db(self):
        yield _DbSessionFacade()

    async def get_conversations(self, *a, **k):
        return []

    async def get_ummo_aliases(self, *a, **k):
        return {}

    async def get_personas(self, *a, **k):
        return []

    async def get_persona_by_id(self, *a, **k):
        return None

    async def get_cron_job(self, *a, **k):
        return None

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("db." + n)

DB_FACADE = _DbFacade()


class _EventQueueFacade:
    """context.get_event_queue()：真实 asyncio.Queue；插件 put 的事件暂存（Lite 无回灌管线）。"""
    def __init__(self):
        self._q = None

    def _queue(self):
        if self._q is None:
            self._q = asyncio.Queue()
        return self._q

    def put_nowait(self, item):
        self._queue().put_nowait(item)

    async def put(self, item):
        await self._queue().put(item)

    async def get(self):
        return await self._queue().get()

    def qsize(self):
        return self._queue().qsize() if self._q is not None else 0

    def empty(self):
        return self._queue().empty() if self._q is not None else True

EVENT_QUEUE = _EventQueueFacade()


class _BotFacade:
    """event.bot / platform.get_client()：aiocqhttp 插件的 call_action 兜底。
    能映射的发送类动作走本机通道；查询类动作返回空结构（避免 await 假对象 TypeError）。"""
    def __init__(self):
        self.api = self

    async def call_action(self, action, **params):
        return await _bot_call_action(action, params)

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        _note_missing_attr("bot." + n)
        return _any_stub_type("bot." + n)


async def _bot_call_action(action, params):
    act = str(action or "").lower()
    text = str(params.get("message") or params.get("text") or "")
    try:
        if act in ("send_group_msg", "send_private_msg"):
            gid = params.get("group_id")
            uid = params.get("user_id")
            key = ("group:" + str(gid)) if gid else ("c2c:" + str(uid or ""))
            if text and key not in ("group:", "c2c:"):
                _java_send_parts(key, [{"type": "text", "text": text}])
            return {"message_id": "lite", "message_id_str": "lite"}
        if act in ("upload_group_file", "upload_private_file"):
            gid = params.get("group_id")
            uid = params.get("user_id")
            key = ("group:" + str(gid)) if gid else ("c2c:" + str(uid or ""))
            name = str(params.get("name") or "文件")
            furl = str(params.get("file") or "")
            if key and furl:
                # 1.7.442：按真实文件段落投递（旧版拼成一句「📎 名称/路径」文本，
                # 测试台 kk 里既拿不到文件、真实环境也发不出去）
                part = {"type": "file", "name": name}
                if furl.startswith(("http://", "https://")):
                    part["url"] = furl
                else:
                    part["path"] = furl
                if not _java_send_parts(key, [part]):
                    _fallback_deliver(key, [part])
            return None
        if act in ("get_group_list", "get_group_member_list", "get_friend_list"):
            return []
        if act in ("get_group_member_info", "get_stranger_info", "get_login_info"):
            if act == "get_login_info":
                return {"user_id": int(_BOT_IDENTITY.get("self_id") or 0), "nickname": "AstrBotLite"}
            return {}
    except Exception:
        pass
    logger.info("[bot] call_action 未处理: %s %s" % (act, str(params)[:120]))
    return None


# ---- 会话/发送通道：Python → Kotlin PyBridge ----
_JAVA_PY_BRIDGE = None


def _py_bridge():
    global _JAVA_PY_BRIDGE
    if _JAVA_PY_BRIDGE is not None:
        return _JAVA_PY_BRIDGE
    try:
        from java import jclass
        _JAVA_PY_BRIDGE = jclass("com.astrbot.lite.core.PyBridge")
    except Exception:
        _JAVA_PY_BRIDGE = False
    return _JAVA_PY_BRIDGE


def _java_send_parts(session_key, parts):
    """调用 Kotlin PyBridge.sendChain 主动发送；返回是否至少有一个 part 被接收。"""
    if not session_key or not parts:
        return False
    bridge = _py_bridge()
    if not bridge:
        return False
    try:
        return bool(bridge.sendChain(str(session_key), json.dumps(parts, ensure_ascii=False)))
    except Exception:
        logger.warning("[send] PyBridge 调用失败: %s" % traceback.format_exc(limit=1))
        return False


_notify_warned = [False]
_notify_fail_warned = [False]
_notify_err_warned = [False]


def _java_notify_key(key, text):
    """按键直接推送一条文本（进度泵用，不依赖 event 对象）。"""
    try:
        bridge = _py_bridge()
        if not bridge or not key or not text:
            return False
        return bool(bridge.notifyText(str(key), str(text)))
    except Exception:
        return False


# 当前正在处理的 dispatch 事件（context.send_message 兜底投递时挂载富媒体段落用）
_CURRENT_EV = [None]
# 兜底文本的节流表：key → 上次推送时间（进度类短文本 2.5s 内只推一条，避免刷屏）
_FALLBACK_LAST = {}


def _fallback_deliver(key, parts):
    """主动发送通道不可用（测试台/未连接）时的兜底：
    文本走实时通道，图片/语音/视频/文件段落并入本轮回复，避免插件发的东西静默消失。"""
    try:
        ev = _CURRENT_EV[0]
        texts, media = [], []
        for p in (parts or []):
            t = p.get("type")
            if t == "text":
                if p.get("text"):
                    texts.append(str(p["text"]))
            elif t in ("image", "record", "video", "file"):
                media.append(p)
        if texts:
            txt = "\n".join(texts)
            now = time.time()
            last = _FALLBACK_LAST.get(key)
            # 短文本视为进度刷新，节流；长文本（最终说明）不节流
            if last and now - last < 2.5 and len(txt) < 60:
                pass
            else:
                _FALLBACK_LAST[key] = now
                if not _java_notify_key(key, txt) and ev is not None:
                    try:
                        ev._pending_sends.append(txt)
                    except Exception:
                        pass
        if media:
            if ev is None:
                logger.warning("[send] 主动通道不可用且没有可挂载的事件，%d 个段落丢失" % len(media))
            else:
                try:
                    ev._pending_parts.extend(media)
                    logger.info("[send] 主动通道不可用 → %d 个富媒体段落转入本轮回复: %s" % (
                        len(media), [p.get("type") for p in media]))
                except Exception:
                    pass
    except Exception:
        logger.warning("[send] 兜底投递异常: %s" % traceback.format_exc(limit=3))


def _java_notify_text(ev, text):
    """1.7.434：把插件生成器的中间进度文本即时推给界面（测试台控制台 / 真实 QQ）。"""
    try:
        bridge = _py_bridge()
        # 1.7.439：原来只判 is None，而 _py_bridge() 失败时返回的是 False，
        # 于是走到 bridge.notifyText 抛 AttributeError 又被下面 except 静默吞掉——
        # 表现就是「进度一条都没有，最后整段文本一次性出现」。改成假值判断 + 一次性告警。
        if not bridge:
            if not _notify_warned[0]:
                _notify_warned[0] = True
                logger.warning("[notify] PyBridge 不可用：插件进度会攒到命令结束才出现")
            return False
        if not text:
            return False
        key = _session_to_key(getattr(ev, "unified_msg_origin", "") or getattr(ev, "session", ""))
        if not key:
            raw = str(getattr(ev, "session", "") or "").strip()
            if raw and ":" not in raw:
                key = "c2c:" + raw
        if not key:
            return False
        ok = bool(bridge.notifyText(str(key), str(text)))
        if not ok and not _notify_fail_warned[0]:
            _notify_fail_warned[0] = True
            logger.warning("[notify] 进度推送被拒绝（key=%s）：界面可能收不到中间进度" % key)
        return ok
    except Exception:
        if not _notify_err_warned[0]:
            _notify_err_warned[0] = True
            logger.warning("[notify] 进度推送异常: %s" % traceback.format_exc(limit=3))
        return False


async def _drain_stream(g, ev):
    """1.7.434：边消费异步生成器边把文本进度推给界面，返回全部产出。

    旧实现用 _await_if_needed 一次性 drain，插件先 yield「开始下载」再耗几十秒下载，
    用户要等全部结束才看到第一句话，表现成「点了没反应」。
    """
    out = []
    streamed = 0
    async for it in g:
        try:
            txt = _split_result(it)[0]
            if txt and _java_notify_text(ev, txt):
                streamed += 1
        except Exception:
            pass
        out.append(it)
    try:
        # 用 __dict__ 取：_Event.__getattr__ 会为缺失属性返回桩对象，getattr 默认值不生效
        _d = getattr(ev, "__dict__", None) or {}
        ev._streamed_count = int(_d.get("_streamed_count", 0)) + streamed
    except Exception:
        pass
    return out


def _session_to_key(session):
    """UMO / MessageSession / 本机 sessionKey → "group:openid" 或 "c2c:openid"。"""
    if session is None:
        return ""
    if isinstance(session, str):
        s = session.strip()
        if not s:
            return ""
        if s.startswith(("group:", "c2c:")):
            return s
        parts = s.split(":")
        if len(parts) >= 3:
            msg_type = str(parts[-2]).lower()
            sid = str(parts[-1]).strip()
            if "group" in msg_type:
                return "group:" + sid
            return "c2c:" + sid
        if ":" in s:
            a, b = s.split(":", 1)
            if a in ("group", "c2c"):
                return a + ":" + b
        return ""
    try:
        mt = str(getattr(session, "message_type", "") or "").lower()
        is_group = bool(getattr(session, "is_group", False))
        sid = str(getattr(session, "session_id", "") or getattr(session, "id", "") or "")
        # MessageSession.from_str("qq_official:GroupMessage:123") → session_id="GroupMessage:123"
        if ":" in sid:
            parts = sid.split(":")
            if len(parts) >= 2:
                if "group" in parts[-2].lower():
                    is_group = True
                sid = parts[-1]
        if sid:
            return ("group:" if ("group" in mt or is_group) else "c2c:") + sid
    except Exception:
        pass
    return ""


def _render_text_image(text, width=720):
    """1.7.322：本地 T2I 降级——用 Pillow 把文本渲染成 PNG 文字卡。
    不是官方 HTML 模板渲染，但能让签到卡/长文/状态卡的插件真正发出图片而不是报错。"""
    from PIL import Image as _PILImage, ImageDraw as _PILDraw, ImageFont as _PILFont
    text = str(text or "")
    width = max(320, int(width or 720))
    font_size = 28
    line_height = 40
    margin = 28
    font = None
    for fp in (
        "/system/fonts/NotoSansCJK-Regular.ttc",
        "/system/fonts/NotoSansSC-Regular.otf",
        "/system/fonts/DroidSansFallback.ttf",
        "/system/fonts/NotoSansCJKjp-Regular.otf",
    ):
        try:
            if os.path.isfile(fp):
                font = _PILFont.truetype(fp, font_size, index=0)
                break
        except Exception:
            continue
    if font is None:
        try:
            font = _PILFont.truetype("DejaVuSans.ttf", font_size)
        except Exception:
            font = _PILFont.load_default()

    tmp = _PILImage.new("RGB", (width, 100), (255, 255, 255))
    draw = _PILDraw.Draw(tmp)
    max_w = width - margin * 2
    lines = []
    for raw in (text.splitlines() or [""]):
        if not raw:
            lines.append("")
            continue
        cur = ""
        for ch in raw:
            try:
                w = draw.textlength(cur + ch, font=font)
            except Exception:
                w = len(cur + ch) * font_size * 0.6
            if w <= max_w:
                cur += ch
            else:
                if cur:
                    lines.append(cur)
                cur = ch
        lines.append(cur)
    if len(lines) > 90:
        lines = lines[:90] + ["…"]
    height = min(5000, margin * 2 + max(1, len(lines)) * line_height)
    img = _PILImage.new("RGB", (width, height), (255, 255, 255))
    draw = _PILDraw.Draw(img)
    y = margin
    for line in lines:
        try:
            draw.text((margin, y), line, fill=(32, 38, 46), font=font)
        except Exception:
            pass
        y += line_height
    out_dir = _lite_path("data", "t2i_cache")
    try:
        os.makedirs(out_dir, exist_ok=True)
    except Exception:
        pass
    name = "t2i_%s.png" % (abs(hash(text)) % 10_000_000)
    path = os.path.join(out_dir, name)
    img.save(path, "PNG")
    return path


def _strip_html(s):
    try:
        import html as _html
        s = re.sub(r"(?is)<(script|style).*?</\1>", "", str(s))
        s = re.sub(r"(?s)<[^>]+>", "\n", s)
        s = _html.unescape(s)
        s = re.sub(r"\n{3,}", "\n\n", s)
        return s.strip()
    except Exception:
        return str(s)


class _HtmlRendererFacade:
    """context.html_renderer：本地 Pillow 文字卡降级（官方模板/HTML 引擎不可用）。"""

    async def render_t2i(self, text, return_url=True, template_name=None, endpoint=None, **k):
        return _render_text_image(text)

    async def render_custom_template(self, tmpl, data, return_url=True, **k):
        html = str(tmpl or "")
        try:
            import jinja2
            html = jinja2.Template(html).render(**(data or {}))
        except Exception:
            try:
                html = html.format(**(data or {}))
            except Exception:
                pass
        return _render_text_image(_strip_html(html))

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("html_renderer." + n)

HTML_RENDERER = _HtmlRendererFacade()


class _PluginCtx:
    """register 装饰器目标 + 配置上下文：dispatch 时注入 context.config = {key:value}"""
    config = {}
    agent = _AgentFacade()
    html_renderer = HTML_RENDERER
    _db = DB_FACADE
    _event_queue = EVENT_QUEUE

    @property
    def plugin_manager(self):
        return self

    @property
    def _star_manager(self):
        return STAR_MANAGER

    @property
    def _config(self):
        return self.config

    @property
    def provider_manager(self):
        return PROVIDER_MANAGER

    @property
    def platform_manager(self):
        return PLATFORM_MANAGER

    @property
    def persona_manager(self):
        return PERSONA_MANAGER

    @property
    def conversation_manager(self):
        return CONVERSATION_MANAGER

    @property
    def conversations(self):
        return CONVERSATION_MANAGER

    @property
    def message_history_manager(self):
        return MESSAGE_HISTORY_MANAGER

    @property
    def kb_manager(self):
        return KB_MANAGER

    @property
    def cron_manager(self):
        return CRON_MANAGER

    @property
    def astrbot_config_mgr(self):
        return self

    @property
    def registered_web_apis(self):
        return [(r[0], r[1], r[2], r[3]) for r in list(_WEB_APIS)]

    @property
    def decision(self):
        return _DecisionFacade()

    @property
    def agent(self):
        return _AgentFacade()

    @property
    def html_renderer(self):
        return _HtmlRendererFacade()

    def get_conf(self, umo=None):
        return self.get_config(umo)

    def get_plugin_config(self, name, default=""):
        return self.config.get(name, default)

    def get_config(self, *a, **k):
        """1.7.318：官方 context.get_config()（宿主全局配置）。
        记忆面板用 config.dashboard.username 判断面板管理员：宿主没这个方法时
        `_is_bound_dashboard_admin` 恒 False → summary_status 等路由永远 403。
        Lite 本机 App 用户即管理员，这里返回与 _CtxReq.username 一致的管理员名。"""
        return {
            "dashboard": {"username": _LITE_ADMIN_USER},
            "t2i_endpoint": "",
            "t2i_active_template": "",
            "platform_settings": [],
            "provider_settings": {},
        }

    def register_web_api(self, route, view_handler, methods=None, desc=""):
        """插件 Web API 注册（对齐官方 context.register_web_api）"""
        _register_web_api(route, view_handler, methods, desc)

    # ---- Provider（1.7.322：市场 183+ 插件使用）----
    def get_using_provider(self, umo=None, *a, **k):
        return _ProviderFacade() if _provider_enabled() else None

    async def get_using_provider_async(self, umo=None, *a, **k):
        return self.get_using_provider(umo)

    def get_provider_by_id(self, provider_id, *a, **k):
        if not provider_id:
            return None
        return _ProviderFacade(provider_id) if _provider_enabled() else None

    def get_all_providers(self, *a, **k):
        return [_ProviderFacade()] if _provider_enabled() else []

    async def get_current_chat_provider_id(self, umo=None, *a, **k):
        if not _provider_enabled():
            raise RuntimeError("Provider not found")
        return "astrbot_lite_chat"

    def get_all_tts_providers(self, *a, **k):
        return []

    def get_all_stt_providers(self, *a, **k):
        return []

    def get_all_embedding_providers(self, *a, **k):
        return []

    def get_all_rerank_providers(self, *a, **k):
        return []

    def get_rerank_provider_by_id(self, *a, **k):
        return None

    def get_using_tts_provider(self, umo=None, *a, **k):
        return None

    async def get_using_tts_provider_async(self, umo=None, *a, **k):
        return None

    def get_using_stt_provider(self, umo=None, *a, **k):
        return None

    async def get_using_stt_provider_async(self, umo=None, *a, **k):
        return None

    # ---- 消息 / 平台 / 插件注册表（1.7.322）----
    async def send_message(self, session, message_chain=None, *a, **k):
        """context.send_message：主动发送消息。session 支持 UMO / MessageSession / "group:id"。"""
        parts = _chain_parts(message_chain)
        key = _session_to_key(session)
        if not key:
            logger.warning("[send] 无法解析会话地址：%s" % str(session)[:120])
            return False
        logger.info("[send] context.send_message key=%s 组件=%s" % (
            key, [p.get("type") for p in (parts or [])]))
        if _java_send_parts(key, parts):
            return True
        # 1.7.439：主动通道不可用（测试台 / 未连接）时不能把内容丢掉——
        # JM-Cosmos 就是用 context.send_message 发产物 zip 的，旧版这里直接 return False，
        # 于是「下载完成、文件却没出现」。这里文本走实时通道、媒体段落并入本轮回复。
        _fallback_deliver(key, parts)
        return False

    def get_platform_inst(self, platform_id=None, *a, **k):
        return _PlatformFacade(platform_id)

    def get_platform(self, platform_type=None, *a, **k):
        return _PlatformFacade()

    def get_platform_id(self, *a, **k):
        return str(_BOT_IDENTITY.get("platform") or "qq_official")

    def get_all_stars(self, *a, **k):
        return [_star_meta(p) for p in list(_REGISTRY.keys()) if _star_meta(p) is not None]

    def get_registered_star(self, star_name, *a, **k):
        return _star_meta(star_name)

    def get_self_id(self, *a, **k):
        return str(_BOT_IDENTITY.get("self_id") or "")

    def get_data_dir(self, *a, **k):
        try:
            import pathlib
            return pathlib.Path(_StarTools.get_data_dir(_current_plugin_id or "unknown"))
        except Exception:
            return _lite_path("data", "plugin_data", _current_plugin_id or "unknown")

    def get_plugin_data_dir(self, *a, **k):
        return self.get_data_dir()

    async def get_locale(self, umo=None, *a, **k):
        return "zh-CN"

    def get_db(self, *a, **k):
        return DB_FACADE

    def get_event_queue(self, *a, **k):
        return EVENT_QUEUE

    # ---- LLM 工具 / Agent ----
    def add_llm_tools(self, *tools, **kwargs):
        """1.7.298：context.add_llm_tools —— 登记 FunctionTool 到全局注册表。

        Lite 无 LLM 工具执行器，但登记元数据（name/description/parameters）后：
        1) 生命周期不再静默；2) 后续可通过 get_llm_tools() 检视/在 AI 桥里注入工具描述。
        1.7.315：函数/裸对象统一包一层工具形态（name/parameters/handler_module_path），
        供 get_llm_tool_manager().get_func() 读改（记忆面板初始化依赖）。
        """
        for tool in tools:
            try:
                obj = tool if _is_tool_like(tool) else _LLMToolWrapper(tool)
                name = getattr(obj, "name", None) or getattr(tool, "__name__", type(tool).__name__)
                _LLM_TOOLS[str(name)] = obj
                _capture_log("[llm_tool] 注册工具: " + str(name))
            except Exception:
                pass
        return None

    def get_llm_tool_manager(self, *a, **k):
        """1.7.315：context.get_llm_tool_manager —— 官方 4.x 工具管理器。
        记忆面板 initialize 会用 manager.get_func(name) 读 handler_module_path 并覆盖
        parameters；旧版没有此方法 → AttributeError → 整个插件初始化降级。"""
        return _LLM_TOOL_MANAGER

    def activate_llm_tool(self, name, *a, **k):
        try:
            obj = _LLM_TOOLS.get(str(name))
            if obj is None:
                return False
            try:
                obj.active = True
            except Exception:
                pass
            return True
        except Exception:
            return False

    def deactivate_llm_tool(self, name, *a, **k):
        try:
            obj = _LLM_TOOLS.get(str(name))
            if obj is None:
                return False
            try:
                obj.active = False
            except Exception:
                pass
            return True
        except Exception:
            return False

    async def tool_loop_agent(self, *, event=None, chat_provider_id=None, **kwargs):
        """4.30+ Agent 运行时：降级为一次 llm_generate（不执行工具循环）。"""
        prompt = None
        try:
            prompt = getattr(event, "message_str", None) or getattr(event, "text", None)
            if not prompt and isinstance(getattr(event, "message", None), str):
                prompt = event.message
        except Exception:
            prompt = None
        if prompt is None:
            prompt = str(kwargs.get("prompt") or "")
        kwargs.pop("event", None)
        return await _llm_generate_impl(prompt=prompt, **kwargs)

    async def llm_generate(self, **kwargs):
        """context.llm_generate（对齐官方 4.5.7）：走 Lite AI 桥（set_ai_bridge 注入的配置）"""
        return await _llm_generate_impl(**kwargs)

context = _PluginCtx()

class Plugin:
    def __init__(self, *a, **k):
        pass

class PluginConfig:
    def __init__(self, *a, **k):
        pass

# ---------------------------------------------------------------- register / command
_current_plugin_id = None


def _force_lite_performance(inst):
    """1.7.309：把插件的 performance.enabled 强制为 True（Lite 内存受限）。

    插件会在 __init__/迁移里重建自己的 config，单靠默认值/注入配置可能被覆盖；
    实例化后直接改实例上的 config 引用，确保 initialize() 注册路由时读到 True。
    """
    if not _FORCE_PERF_MODE:
        return
    try:
        c = getattr(inst, "config", None)
        if not isinstance(c, dict):
            return
        perf = c.get("performance")
        if not isinstance(perf, dict):
            perf = {}
        if perf.get("enabled") is not True:
            perf["enabled"] = True
            c["performance"] = perf
            _capture_log("[config] 已为插件启用性能模式（Lite 低内存 WebView）")
    except Exception:
        pass

def _as_str_list(value):
    """把装饰器标记的别名统一成字符串列表（兼容误写成字符串/None/占位对象）。"""
    if not value:
        return []
    if isinstance(value, str):
        return [value]
    try:
        return [str(x) for x in value]
    except Exception:
        return []


def _direct_attr(obj, name, default=None):
    """只读对象自带的真实属性，不触发占位类的 __getattr__。
    1.7.315：占位类（_any_stub_type）对任何未知属性都会造出新的占位类；
    旧版收集器用 getattr(obj, "_astr_cmd") 会把假属性当成命令/正则注册，
    再迭代假的 _astr_alias 就报
    "TypeError: 'Mmcompastralias' object is not iterable"（记忆面板实测）。"""
    try:
        d = getattr(obj, "__dict__", None)
        if d is not None and name in d:
            return d[name]
    except Exception:
        pass
    # classmethod/staticmethod 绑定对象：标记在底层函数上
    try:
        fn = getattr(obj, "__func__", None)
        d = getattr(fn, "__dict__", None) if fn is not None else None
        if d is not None and name in d:
            return d[name]
    except Exception:
        pass
    return default


def _command(name, *a, **k):
    """命令装饰器：打标，稍后统一收集"""
    def deco(fn):
        fn._astr_cmd = name
        return fn
    return deco

def _register(name=None, author=None, desc=None, version=None, required_astralcore_version=None, **kwargs):
    """类注册装饰器：实例化类（尽量），收集带 _astr_cmd 的方法（含基类）"""
    def deco(cls):
        pid = _current_plugin_id or getattr(cls, "__module__", "unknown")
        reg = _REGISTRY.setdefault(pid, {"main": None, "commands": {}, "aliases": {}, "import_error": ""})
        # 1.7.322：@register(name=..., author=...) 的元数据保存下来，get_all_stars/get_registered_star 要用
        if any((name, author, desc, version)):
            reg["meta"] = {
                "name": str(name or pid),
                "author": str(author or ""),
                "desc": str(desc or ""),
                "version": str(version or ""),
            }
        # 实例化：兼容各类构造签名——AstrBot 4.x 常见 (context, config)，旧式 (context) / ()。
        # __init__ 里的 context.register_web_api 等副作用只有实例化成功才会执行（1.7.88 修复根因）。
        inst = None
        # 传 _CtxConfig（带 save_config）：插件 __init__ 常 self.config = config 原样覆盖，
        # 裸 dict 会让插件的 save_config() 调用报 RuntimeError（1.7.88）
        cfg = _CtxConfig(pid, _pending_config(pid))
        for args in ((context, cfg), (context,), (cfg,), (), (None, cfg), (None, None), (None,)):
            try:
                inst = cls(*args)
                break
            except TypeError:
                continue  # 签名不匹配，换下一种
            except Exception:
                logger.error("插件 %s 实例化异常: %s" % (pid, traceback.format_exc(limit=2)))
                break  # 签名匹配但内部出错：不再尝试其它签名（避免重复副作用）
        reg["inst"] = inst
        if inst is not None:
            _force_lite_performance(inst)
        if inst is None:
            logger.warning("插件 %s 实例化失败（构造签名不兼容），命令/注册表可能不完整" % pid)
        for base in getattr(cls, "__mro__", (cls,)):
            for hname in dir(base):
                if hname.startswith("__"):
                    continue
                try:
                    attr = getattr(base, hname)
                except Exception:
                    continue
                cmdname = _direct_attr(attr, "_astr_cmd")
                if not cmdname or not callable(attr):
                    continue
                handler = getattr(inst, hname, attr) if inst is not None else attr
                reg["commands"].setdefault(cmdname, handler)
                for alias in _as_str_list(_direct_attr(attr, "_astr_alias")):
                    reg["aliases"][alias] = cmdname
        return cls
    return deco

def _filter_command(name, *a, **k):
    """旧式 filter.command：打标（含别名），模块级/类级都靠收集器捡回。
    1.7.256 修复：原来忽略 *a，@filter.command("a","b") 的别名 b 永远进不了注册表。
    1.7.262：补齐上游关键字写法 alias={"x"} / aliases=["x"] 与 priority 等参数。"""
    def deco(fn):
        fn._astr_cmd = name
        extra = [str(x) for x in a if x]
        kw_alias = k.get("alias", k.get("aliases"))
        if kw_alias:
            if isinstance(kw_alias, (set, list, tuple)):
                extra += [str(x) for x in kw_alias if x]
            else:
                extra.append(str(kw_alias))
        if extra:
            fn._astr_alias = extra
        return fn
    return deco

class _GroupFn:
    """命令组装饰结果：可当默认 handler 调用（转发原函数），且支持 .command("子") 链式注册。
    对齐 AstrBot filter.command_group 语义（1.7.88）。"""
    def __init__(self, fn, group):
        self._fn = fn
        self._group = str(group or "").strip()
        if self._group:
            self._astr_cmd = self._group   # 组头本身进注册表（无参时命中）

    def __call__(self, *a, **k):
        return self._fn(*a, **k)

    def command(self, sub, *aliases, **k):
        full = ("%s %s" % (self._group, str(sub).strip())).strip()
        group_fn = self

        def deco(fn):
            fn._astr_cmd = full
            extra = [("%s %s" % (group_fn._group, a)).strip() for a in aliases if a]
            kw_alias = k.get("alias", k.get("aliases"))
            if kw_alias:
                _aliases = kw_alias if isinstance(kw_alias, (set, list, tuple)) else [kw_alias]
                extra += [("%s %s" % (group_fn._group, str(a))).strip() for a in _aliases if a]
            if extra:
                fn._astr_alias = extra
            return fn
        return deco

    def group(self, sub, *aliases, **k):
        """1.7.458：多级命令组（如 @漫画.group("推送") → 再 @push_group.command("开")）。
        旧版 __getattr__ 只返回占位类型，占位类型没有 .command → 插件类体执行期
        AttributeError，整个插件导入失败。"""
        sub_group = ("%s %s" % (self._group, str(sub).strip())).strip()

        def deco(fn):
            return _GroupFn(fn, sub_group)
        return deco

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type(str(self._group) + "." + n)


def _command_group(group=None, *a, **k):
    def deco(fn):
        return _GroupFn(fn, group)
    return deco


def _regex(pattern, *a, **k):
    """filter.regex：正则触发（打 _astr_regex 标，dispatch 命中即分发）"""
    def deco(fn):
        fn._astr_regex = str(pattern)
        return fn
    return deco


class _PermissionType:
    """filter.PermissionType：权限枚举（插件用 PermissionType.ADMIN / MEMBER 打标）。

    值对齐 AstrBot 上游：MEMBER=0 / ADMIN=1 / OWNER=2。
    """
    MEMBER = 0
    ADMIN = 1
    OWNER = 2


def _permission_type(*a, **k):
    """filter.permission_type：权限装饰（垫片不鉴权，原样返回保留内层打标）"""
    def deco(fn):
        # 保留权限标记，dispatch/事件分发可按此过滤（Lite 恒放行）
        try:
            fn._astr_permission = a[0] if a else None
        except Exception:
            pass
        return fn
    return deco

def _event_message_type(*a, **k):
    """filter.event_message_type：消息监听（上游 4.x 常用）。
    垫片把它标成“事件处理器”，dispatch 在无命令命中时统一触发。"""
    def deco(fn):
        fn._astr_event = True
        return fn
    return deco

def _platform_adapter_type(*a, **k):
    """filter.platform_adapter_type：平台过滤（Lite 只有 QQ，原样放行）"""
    def deco(fn):
        return fn
    return deco

def _custom_filter(*a, **k):
    """filter.custom_filter / 未知过滤器：原样放行，避免插件 import 期 AttributeError"""
    def deco(fn):
        return fn
    return deco

def _button_action(action_id=None, *a, **k):
    """filter.button_action("插件:按钮ID")：QQ/Telegram 等平台点击按钮后的回调入口。
    不传 ID 时匹配所有按钮回调（对齐上游）。"""
    def deco(fn):
        fn._astr_button_action = str(action_id) if action_id else "*"
        return fn
    return deco


def _on_plugin_loaded(*a, **k):
    """filter.on_plugin_loaded：插件加载完成钩子（_import_plugin 末尾统一触发）"""
    def deco(fn):
        fn._astr_on_loaded = True
        return fn
    return deco


def _on_plugin_unloaded(*a, **k):
    """1.7.298：filter.on_plugin_unloaded —— 插件卸载钩子，terminate_plugin 时统一触发。"""
    def deco(fn):
        fn._astr_on_unloaded = True
        return fn
    return deco


class _FilterMod:
    command = staticmethod(_filter_command)
    async_command = staticmethod(_filter_command)
    command_group = staticmethod(_command_group)
    regex = staticmethod(_regex)
    PermissionType = _PermissionType
    permission_type = staticmethod(_permission_type)
    event_message_type = staticmethod(_event_message_type)
    platform_adapter_type = staticmethod(_platform_adapter_type)
    custom_filter = staticmethod(_custom_filter)
    button_action = staticmethod(_button_action)
    on_plugin_loaded = staticmethod(_on_plugin_loaded)
    on_plugin_unloaded = staticmethod(_on_plugin_unloaded)  # 1.7.298
    # LLM/消息 hook 在模块底部后置绑定（_hook_factory 定义在其后）

# ---------------------------------------------------------------- 插件 Web API（视图后端，1.7.87）
# 对齐 AstrBot 官方 astrbot/api/web.py 语义（轻量兼容版）：
#   context.register_web_api(route, handler, methods, desc) 注册；
#   handler 内 from astrbot.api.web import request / json_response / error_response ...；
#   call_web_api() 由 Kotlin 桥（PluginWebUiActivity → PythonRuntime）调用。
_WEB_APIS = []  # [(route, handler, methods(list), desc, pid)]

class _MultiDict:
    """官方 PluginMultiDict 兼容：get 取最后一个同名值，type 转换失败回 default"""
    def __init__(self, pairs):
        self._pairs = list(pairs or [])

    def get(self, key, default=None, type=None):
        for k, v in reversed(self._pairs):
            if k != key:
                continue
            if type is None:
                return v
            try:
                return type(v)
            except Exception:
                return default
        return default

    def getlist(self, key):
        return [v for k, v in self._pairs if k == key]

    def keys(self):
        out = []
        for k, _ in self._pairs:
            if k not in out:
                out.append(k)
        return out

    def items(self):
        return list(self._pairs)

    def __contains__(self, key):
        return any(k == key for k, _ in self._pairs)

    def __getitem__(self, key):
        for k, v in reversed(self._pairs):
            if k == key:
                return v
        raise KeyError(key)

    def __bool__(self):
        return bool(self._pairs)


class _UploadFile:
    """官方 PluginUploadFile 兼容（内存缓冲版）：filename/content_type + async save/read/..."""
    def __init__(self, filename, content_type, data, field_name="file"):
        self.filename = filename or "upload.bin"
        self.content_type = content_type or "application/octet-stream"
        self.headers = {}
        self.content_length = len(data)
        self.field_name = field_name
        self._data = data
        self._pos = 0

    async def read(self, size=-1):
        if size is None or size < 0:
            size = len(self._data) - self._pos
        chunk = self._data[self._pos:self._pos + size]
        self._pos += len(chunk)
        return chunk

    async def write(self, data):
        self._data += data
        self.content_length = len(self._data)

    async def seek(self, offset):
        self._pos = max(0, int(offset))

    async def close(self):
        pass

    async def save(self, destination, max_bytes=None):
        if max_bytes is not None and len(self._data) > max_bytes:
            raise ValueError("upload exceeds max_bytes")
        with open(str(destination), "wb") as f:
            f.write(self._data)
        return len(self._data)


class _CtxReq:
    """当前 Web 请求（thread-local 绑定，仅 handler 执行期间可读）"""
    _local = threading.local()

    def __init__(self, method, path, plugin_name, username, headers, cookies,
                 content_type, path_params, query_pairs, body_bytes, form_pairs, file_objs):
        self.method = method
        self.path = path
        self.plugin_name = plugin_name
        self.username = username
        self.headers = headers or {}
        self.cookies = cookies or {}
        self.content_type = content_type
        self.client_host = "local"
        self.path_params = path_params or {}
        self.query = _MultiDict(query_pairs)
        # Quart 兼容面（1.7.102 实证：插件 plugin_api 用 from quart import request）
        # request.args 即 query（.get/.getlist 语义一致）；get_json 同步读 body
        self.args = self.query
        self._body = body_bytes or b""
        self._form = _MultiDict(form_pairs)
        self._files = _MultiDict(file_objs)

    async def body(self):
        return self._body

    async def json(self, default=None):
        try:
            if not self._body:
                return default
            return json.loads(self._body.decode("utf-8", "replace"))
        except Exception:
            return default

    def get_json(self, silent=False, force=False, cache=True):
        """Quart/Flask request.get_json() 形态：同步可读 + 可 await 双形态（_AwaitableDict）"""
        if not self._body:
            return _AwaitableDict()
        try:
            v = json.loads(self._body.decode("utf-8", "replace"))
            return _AwaitableDict(v) if isinstance(v, dict) else (v if v is not None else _AwaitableDict())
        except Exception:
            if silent:
                return _AwaitableDict()
            raise

    async def form(self):
        return self._form

    async def files(self):
        return self._files


class _ReqProxy:
    """模块级 request 代理：属性/方法转发到当前线程绑定的 _CtxReq"""
    def _cur(self):
        r = getattr(_CtxReq._local, "req", None)
        if r is None:
            raise RuntimeError("astrbot.api.web.request 仅在插件 Web API handler 执行期间可用")
        return r

    def __getattr__(self, name):
        return getattr(self._cur(), name)


request = _ReqProxy()


class _WebResp:
    """handler 返回值包装：json/file/stream 三类（file/stream 本地桥暂不支持，明确报错）"""
    def __init__(self, kind, body, status_code=200, headers=None, filename=None, content_type=None):
        self.kind = kind
        self.body = body
        self.status_code = status_code
        self.headers = headers or {}
        self.filename = filename
        self.content_type = content_type


def _json_response(data=None, *, status_code=200, headers=None):
    return _WebResp("json", {} if data is None else data, status_code, headers)


def _error_response(message, *, status_code=400, data=None, headers=None):
    return _json_response({"status": "error", "message": message, "data": data},
                          status_code=status_code, headers=headers)


def _file_response(path, *, filename=None, content_type=None, headers=None):
    return _WebResp("file", str(path), 200, headers, filename, content_type or "application/octet-stream")


def _stream_response(content, *, content_type="text/event-stream", status_code=200, headers=None):
    return _WebResp("stream", content, status_code, headers, None, content_type)


def _jsonify(*args, **kwargs):
    """quart.jsonify 兼容：jsonify(dict) / jsonify(*args)"""
    payload = args[0] if len(args) == 1 else (list(args) if args else None)
    return _json_response(payload)


# ---------------------------------------------------------------- SSE 流式响应（1.7.322）
# 官方 stream_response(async_generator) → 本地 HTTP 服务逐块写出。
# 旧版把 stream 直接当“不支持”返回，bili 登录/控制台日志等 24 个插件永远收不到推送。
_STREAMS = {}
_STREAM_SEQ = 0
_STREAM_LOCK = threading.RLock()
_LOOP_THREAD = None


def _ensure_loop_thread():
    """确保持久事件循环真的在跑（SSE 生成器需要在后台持续迭代）。
    未运行时启动一条守护线程 run_forever；已在跑（run_until_complete）则直接复用。"""
    global _LOOP_THREAD
    loop = _get_loop()
    if loop.is_running():
        return loop
    with _STREAM_LOCK:
        if _LOOP_THREAD is None or not _LOOP_THREAD.is_alive():
            def _run():
                try:
                    asyncio.set_event_loop(loop)
                    loop.run_forever()
                except Exception:
                    pass
            _LOOP_THREAD = threading.Thread(target=_run, name="astralite-loop", daemon=True)
            _LOOP_THREAD.start()
            for _ in range(100):
                if loop.is_running():
                    break
                time.sleep(0.01)
    return loop


class _StreamHandle:
    """把插件的 async generator 搬到持久 loop 上迭代，经线程安全队列供本地 HTTP 逐块拉取。"""

    def __init__(self, gen):
        self.gen = gen
        self.queue = queue.Queue(maxsize=300)
        self.closed = False
        loop = _ensure_loop_thread()
        self.future = asyncio.run_coroutine_threadsafe(self._run(), loop)

    async def _run(self):
        try:
            async for chunk in self.gen:
                if self.closed:
                    break
                while not self.closed:
                    try:
                        self.queue.put(("chunk", chunk), timeout=0.5)
                        break
                    except queue.Full:
                        continue
        except asyncio.CancelledError:
            pass
        except Exception as e:
            try:
                self.queue.put(("error", str(e)), timeout=1)
            except Exception:
                pass
        finally:
            try:
                self.queue.put(("end", None), timeout=1)
            except Exception:
                pass

    def pull(self, timeout=8.0):
        if self.closed:
            return json.dumps({"kind": "end"})
        try:
            kind, data = self.queue.get(timeout=float(timeout))
        except queue.Empty:
            return json.dumps({"kind": "keepalive"})
        if kind == "chunk":
            if isinstance(data, bytes):
                return json.dumps({"kind": "chunk", "b64": base64.b64encode(data).decode("ascii")})
            return json.dumps({"kind": "chunk", "text": str(data)})
        if kind == "error":
            return json.dumps({"kind": "error", "error": str(data)})
        return json.dumps({"kind": "end"})

    def close(self):
        self.closed = True
        try:
            self.future.cancel()
        except Exception:
            pass
        try:
            self.queue.put(("end", None), timeout=1)
        except Exception:
            pass


def _register_stream(gen):
    global _STREAM_SEQ
    if gen is None or not hasattr(gen, "__aiter__"):
        return ""
    with _STREAM_LOCK:
        _STREAM_SEQ += 1
        hid = "s%d" % _STREAM_SEQ
        _STREAMS[hid] = _StreamHandle(gen)
        return hid


def pull_web_stream(hid, timeout=8.0):
    h = _STREAMS.get(str(hid))
    if h is None:
        return json.dumps({"kind": "end"})
    try:
        return h.pull(timeout)
    except Exception as e:
        return json.dumps({"kind": "error", "error": str(e)})


def close_web_stream(hid):
    h = _STREAMS.pop(str(hid), None)
    if h is not None:
        try:
            h.close()
        except Exception:
            pass
    return "true"


class _StarBase:
    """astrbot.api.star.Star / AstrBotPlugin 基类：兼容 (context)/(context, config) 构造签名。
    self.context 恒为全局 context（register_web_api 写全局注册表）。"""
    def __init__(self, ctx=None, config=None, *a, **k):
        self.context = context
        self.config = _CtxConfig(
            _current_plugin_id or "",
            dict(config) if isinstance(config, dict) else {}
        )

    async def text_to_image(self, text, return_url=True, template_name=None, umo=None, **k):
        """官方 Star.text_to_image：本地 Pillow 文字卡降级（返回本地 PNG 路径）。"""
        return _render_text_image(text)

    async def html_render(self, tmpl, data, return_url=True, options=None, umo=None, **k):
        """官方 Star.html_render：Jinja2 渲染后转纯文本，再出文字卡。"""
        return await HTML_RENDERER.render_custom_template(tmpl, data, return_url)

    # ---- 1.7.459：插件 KV 存储（官方 Star.get_kv_data / put_kv_data） ----
    # Suwayomi 等插件用 self.get_kv_data 持久化订阅与时间戳；旧版基类没有这两个方法，
    # Web 接口直接 AttributeError: 'SuwayomiPlugin' object has no attribute 'get_kv_data'。
    # 落盘到 <插件数据目录>/kv.json，进程重启后仍在。
    def _kv_file(self):
        pid = getattr(self.config, "_pid", "") or _current_plugin_id or "unknown"
        return os.path.join(_lite_path("data", "plugin_data", pid), "kv.json")

    def _kv_load(self):
        try:
            with open(self._kv_file(), "r", encoding="utf-8") as f:
                d = json.load(f)
            return d if isinstance(d, dict) else {}
        except Exception:
            return {}

    def _kv_save(self, d):
        try:
            p = self._kv_file()
            tmp = p + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(d, f, ensure_ascii=False, default=str)
            os.replace(tmp, p)
        except Exception as e:
            logger.warning("[KV] 保存失败: %s" % e)

    async def get_kv_data(self, key, default=None, *a, **k):
        d = self._kv_load()
        return d.get(key, default)

    async def put_kv_data(self, key, value=None, *a, **k):
        d = self._kv_load()
        if value is None:
            d.pop(key, None)
        else:
            d[key] = value
        self._kv_save(d)
        return True

    async def delete_kv_data(self, key, *a, **k):
        return await self.put_kv_data(key, None)


# ---- 消息组件：补齐官方 core.message.components 的常用类型（1.7.301） ----
class _BaseMessageComponent:
    """轻量消息组件基类：位置参数按官方常见字段落位，其余 kwargs 存属性。

    1.7.444：所有组件都必须继承它——插件常用 `isinstance(x, BaseMessageComponent)`
    过滤消息链（JM-Cosmos 发产物 zip 时就是这样），旧版 File/Image 等是裸类，
    过滤后链变空 → chain_result([]) → 文件静默消失。
    """
    _POS_FIELDS = ("file", "url", "text", "qq", "name", "uin")

    def __init__(self, *a, **k):
        for i, key in enumerate(self._POS_FIELDS):
            if i < len(a):
                setattr(self, key, a[i])
        for key, val in k.items():
            setattr(self, key, val)

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("message_component." + n)


class _Image(_BaseMessageComponent):
    """astrbot.api.all.Image：消息图片占位（from_url/from_file/fromFileSystem 返回实例）。

    1.7.322：补 file/base64 字段。旧版只存 url，`Image.fromFileSystem(path)` 与
    `MessageChain.base64_image(b64)` 都会丢内容，富媒体发送时只能退化/丢失。
    """
    def __init__(self, *a, **k):
        self.url = str(a[0]) if a else str(k.get("url") or "")
        self.file = str(k.get("file") or k.get("path") or "")
        self.path = self.file
        self.base64 = str(k.get("base64") or k.get("b64") or "")

    @staticmethod
    def from_url(u=None, *a, **k):
        return _Image(u)

    @staticmethod
    def from_file(p=None, *a, **k):
        return _Image(file=p)

    @staticmethod
    def fromFileSystem(p=None, *a, **k):
        return _Image(file=p)

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("Image." + n)


class _Plain(_BaseMessageComponent):
    """astrbot.api.message_components.Plain：文本组件"""
    def __init__(self, text="", *a, **k):
        self.text = str(text)


class _File(_BaseMessageComponent):
    """astrbot.api.message_components.File：文件组件（签到数据导出等插件用）。

    官方签名 File(name=..., file=...)；file 可为本地路径或 URL。
    """
    def __init__(self, name="", file="", url=None, *a, **k):
        self.name = str(name or "")
        self.file = str(file or url or "")
        self.url = self.file

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("File." + n)


class _Node(_BaseMessageComponent):
    """astrbot.api.message_components.Node：合并转发消息节点（pixiv 搜索用）。

    官方签名 Node(uin=..., name=..., content=[...])；uin 是字符串（可能是非数字 self_id）。
    """
    def __init__(self, uin="", name="", content=None, *a, **k):
        self.uin = str(uin)
        self.name = str(name)
        self.content = content if content is not None else []

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("Node." + n)


class _Nodes(_BaseMessageComponent):
    """astrbot.api.message_components.Nodes：合并转发消息容器（Nodes([Node(...), ...])）。"""
    def __init__(self, nodes=None, *a, **k):
        self.nodes = list(nodes or [])

    def __iter__(self):
        return iter(self.nodes)

    def __len__(self):
        return len(self.nodes)

    def append(self, node):
        self.nodes.append(node)

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("Nodes." + n)


class _At(_BaseMessageComponent):
    """astrbot.api.message_components.At（QQ 官方文本里 @ 用纯文本近似）"""
    def __init__(self, qq="", *a, **k):
        self.qq = qq

class _Button(_BaseMessageComponent):
    """astrbot.api.message_components.Button（AstrBot 4.x 交互按钮）"""
    class Style:
        PRIMARY = 1
        SECONDARY = 0
        SUCCESS = 2
        DANGER = 3
        LINK = 0

    class CallbackAction:
        def __init__(self, data=None, **k):
            self.data = data

    class UrlAction:
        def __init__(self, url="", **k):
            self.url = url

    def __init__(self, id="", label="", action=None, style=None, *a, **k):
        self.id = str(id or "")
        self.label = str(label or "")
        self.action = action
        self.style = style

class _ActionRow(_BaseMessageComponent):
    """astrbot.api.message_components.ActionRow：一行按钮 + 不支持平台的回退文案"""
    def __init__(self, buttons=None, action_timeout=None, fallback_text="", *a, **k):
        self.buttons = list(buttons or [])
        self.fallback_text = str(fallback_text or "")

def _qq_button_rows(row):
    """把 ActionRow 转成 QQ 官方 keyboard.content.rows 结构（最多 5 行 × 5 按钮）"""
    btns = []
    for b in (row.buttons or [])[:5]:
        act = getattr(b, "action", None)
        label = getattr(b, "label", "") or "按钮"
        if isinstance(act, _Button.UrlAction):
            action = {
                "type": 0,
                "permission": {"type": 2},
                "data": str(getattr(act, "url", "") or ""),
                "unsupport_tips": row.fallback_text or "请升级 QQ 后使用按钮",
            }
        else:
            data = act.data if isinstance(act, _Button.CallbackAction) else {}
            try:
                data_str = json.dumps(data, ensure_ascii=False)
            except Exception:
                data_str = str(data)
            action = {
                "type": 1,
                "permission": {"type": 2},
                "data": data_str,
                "unsupport_tips": row.fallback_text or "请升级 QQ 后使用按钮",
            }
        btns.append({
            "id": getattr(b, "id", "") or str(len(btns) + 1),
            "render_data": {
                "label": label,
                "visited_label": label,
                "style": 1 if getattr(b, "style", 0) == _Button.Style.PRIMARY else 0,
            },
            "action": action,
        })
    return {"buttons": btns} if btns else None


# ---------------------------------------------------------------- AstrBot 路径工具（1.7.301）
# 1.7.301：官方 astrbot.core.utils.astrbot_path 必须返回**真实可写路径字符串**。
# 旧版走万能 stub 返回占位类（getastrbotconfigpath），插件里 Path(...)/os.path.join(...)
# 直接 TypeError: expected str, bytes or os.PathLike object → 整个插件导入失败（陪伴小屋转圈根因）。
_LITE_FILES_ROOT = None

# 1.7.310：是否强制插件页面走“性能模式”。默认关闭——用户需要真实完整界面；
# 仅在低内存/渲染进程反复崩溃时可由后续设置页打开。
_FORCE_PERF_MODE = False


def _lite_files_root():
    """Lite 数据根目录：<App files>/astrbot_data（可写、随 App 数据持久化）。"""
    global _LITE_FILES_ROOT
    if _LITE_FILES_ROOT:
        return _LITE_FILES_ROOT
    try:
        here = os.path.abspath(__file__)  # .../files/apy/_shim/astralite_shim.py
        base = os.path.dirname(os.path.dirname(os.path.dirname(here)))
        if os.path.basename(base) != "files":
            base = os.path.dirname(os.path.dirname(here))  # 兜底：.../files/apy
        root = os.path.join(base, "astrbot_data")
    except Exception:
        root = os.path.join(os.getcwd(), "astrbot_data")
    try:
        os.makedirs(root, exist_ok=True)
    except Exception:
        pass
    _LITE_FILES_ROOT = root
    return root


def _lite_path(*parts, **kwargs):
    p = os.path.realpath(os.path.join(_lite_files_root(), *[str(x) for x in parts]))
    if kwargs.get("ensure", True):
        try:
            os.makedirs(p, exist_ok=True)
        except Exception:
            pass
    return p


def get_astrbot_path():
    """官方：AstrBot 项目源码目录。Lite 用统一 Python 环境目录代替。"""
    return os.path.realpath(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def get_astrbot_root():
    return os.path.realpath(_lite_files_root())


def get_astrbot_data_path():
    return _lite_path("data")


def get_astrbot_config_path():
    return _lite_path("data", "config")


def get_astrbot_plugin_path():
    return _lite_path("data", "plugins")


def get_astrbot_builtin_plugin_path():
    return _lite_path("builtin_stars")


def get_astrbot_plugin_data_path():
    return _lite_path("data", "plugin_data")


def get_astrbot_t2i_templates_path():
    return _lite_path("data", "t2i_templates")


def get_astrbot_webchat_path():
    return _lite_path("data", "webchat")


def get_astrbot_temp_path():
    return _lite_path("data", "temp")


def get_astrbot_skills_path():
    return _lite_path("data", "skills")


def get_astrbot_workspaces_path():
    return _lite_path("data", "workspaces")


def get_astrbot_system_tmp_path():
    try:
        import tempfile as _tf
        p = os.path.realpath(os.path.join(_tf.gettempdir(), ".astrbot"))
        os.makedirs(p, exist_ok=True)
        return p
    except Exception:
        return _lite_path("temp")


def get_astrbot_site_packages_path():
    return _lite_path("data", "site-packages")


def get_astrbot_knowledge_base_path():
    return _lite_path("data", "knowledge_base")


def get_astrbot_backups_path():
    return _lite_path("data", "backups")


class _StarTools:
    """astrbot.core.star.star_tools.StarTools：get_data_dir 对齐官方
    data/plugin_data/{plugin_name}，返回 pathlib.Path（官方语义，插件会 `.mkdir()`/`/ "x"`）。"""
    @staticmethod
    def get_data_dir(plugin_name=None):
        name = plugin_name or _current_plugin_id or "unknown"
        d = _lite_path("data", "plugin_data", str(name).replace(":", "_"))
        try:
            import pathlib
            return pathlib.Path(d)
        except Exception:
            return d

    @staticmethod
    def get_data_file(plugin_name, rel):
        d = _StarTools.get_data_dir(plugin_name)
        try:
            return d / str(rel)
        except Exception:
            return os.path.join(str(d), str(rel))

    @staticmethod
    def initialize(context=None):
        return None

    @staticmethod
    async def send_message(session=None, message_chain=None):
        # 1.7.322：走 context.send_message → PyBridge 主动发送（旧版恒 False，主动消息插件静默失效）
        try:
            return await context.send_message(session, message_chain)
        except Exception:
            return False


# ---------------------------------------------------------------- star_handler / star 注册表（1.7.301）
# 1.7.301：陪伴插件导入时 `tuple(star_handlers_registry)` / `star_registry.append(...)`，
# 旧版万能 stub 不可迭代 → TypeError → 整个插件导入失败。这里给出可迭代的真实注册表。
class _EventType:
    OnAstrBotLoadedEvent = 1
    OnPlatformLoadedEvent = 2
    AdapterMessageEvent = 3
    OnWaitingLLMRequestEvent = 4
    OnLLMRequestEvent = 5
    OnLLMResponseEvent = 6
    OnAgentBeginEvent = 7
    OnAgentDoneEvent = 8
    OnDecoratingResultEvent = 9
    OnCallingFuncToolEvent = 10
    OnUsingLLMToolEvent = 11
    OnLLMToolRespondEvent = 12
    OnAfterMessageSentEvent = 13
    OnPluginErrorEvent = 14
    OnPluginLoadedEvent = 15
    OnPluginUnloadedEvent = 16


class _StarHandlerMetadata:
    def __init__(self, **kwargs):
        for k, v in kwargs.items():
            setattr(self, k, v)

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return None


class _StarHandlersRegistry:
    """官方 StarHandlerRegistry 的最小可用实现（可迭代/可移除/可按事件类型查询）。"""
    def __init__(self):
        self._items = []

    def __iter__(self):
        return iter(list(self._items))

    def __len__(self):
        return len(self._items)

    def __contains__(self, item):
        return item in self._items

    def append(self, item):
        self._items.append(item)

    def register(self, item):
        self._items.append(item)

    def remove(self, item):
        try:
            self._items.remove(item)
        except ValueError:
            pass

    def clear(self):
        self._items.clear()

    def get_handlers_by_event_type(self, event_type):
        return [h for h in self._items if getattr(h, "event_type", None) == event_type]

    def get_handlers_by_event_type_and_priority(self, event_type, priority=None):
        return self.get_handlers_by_event_type(event_type)

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("star_handlers_registry." + n)


star_handlers_registry = _StarHandlersRegistry()
star_registry = []
star_map = {}


class _StarMetadata:
    def __init__(self, **kwargs):
        for k, v in kwargs.items():
            setattr(self, k, v)

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return None


class _LogManager:
    """官方 LogManager：get_plugin_logger 必须返回标准 logging.Logger（有 handlers 列表）。"""
    @staticmethod
    def get_plugin_logger(name="plugin"):
        try:
            import logging as _logging
            lg = _logging.getLogger("astrbot.plugin." + str(name))
            if lg.level == _logging.NOTSET:
                lg.setLevel(_logging.INFO)
            return lg
        except Exception:
            return logger

    @staticmethod
    def get_logger(name="astrbot"):
        try:
            import logging as _logging
            return _logging.getLogger(str(name))
        except Exception:
            return logger


# ---- 消息组件：补齐官方 core.message.components 的常用类型（1.7.301） ----
def _simple_component(name):
    return type(name, (_BaseMessageComponent,), {})


_AtAll = _simple_component("AtAll")
_Face = _simple_component("Face")
_Record = _simple_component("Record")
_Video = _simple_component("Video")
_Reply = _simple_component("Reply")
_Forward = _simple_component("Forward")
_Json = _simple_component("Json")
_Unknown = _simple_component("Unknown")


class _MessageChain(list):
    """官方 MessageChain（list 子类 + 链式调用）。插件运行时构造消息链依赖它。"""
    @property
    def chain(self):
        """官方 MessageChain.chain 就是内部的 list。

        1.7.445：缺这个属性时 __getattr__ 会返回一个「假值桩对象」，
        插件写 `yield event.chain_result(chain.chain)` 就变成 chain_result(空)——
        JM-Cosmos 发送产物 zip 正是这样静默丢掉的（日志只有「准备发送文件」）。
        """
        return list(self)

    def message(self, text):
        self.append(_Plain(str(text)))
        return self

    def at(self, qq):
        self.append(_At(qq))
        return self

    def at_all(self):
        self.append(_AtAll())
        return self

    def url_image(self, url):
        self.append(_Image(url))
        return self

    def file_image(self, path):
        self.append(_Image(file=str(path)))
        return self

    def base64_image(self, b64, **kwargs):
        self.append(_Image(base64=b64))
        return self

    def use_t2i(self, *a, **k):
        return self

    def stop_event(self):
        return self

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("MessageChain." + n)


class _MessageEventResult:
    """官方 MessageEventResult 的最小实现（插件用 .message()/.chain_result() 构造结果）。"""
    def __init__(self, *a, **k):
        self.chain = _MessageChain()

    def message(self, text):
        self.chain.message(text)
        return self

    def at(self, qq):
        self.chain.at(qq)
        return self

    def plain_result(self, text):
        self.chain = _MessageChain([_Plain(str(text))])
        return self

    def chain_result(self, chain):
        self.chain = _MessageChain(list(chain or []))
        return self

    def set_console_log(self, *a, **k):
        return self

    def stop_event(self):
        return self

    def __iter__(self):
        return iter(self.chain)

    def __len__(self):
        return len(self.chain)

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("MessageEventResult." + n)


class _GreedyStr:
    """astrbot.core.star.filter.command.GreedyStr：类型哨兵（作注解/默认值，不实例化）"""
    pass


def _any_stub_type(name):
    """未知符号兜底：可实例化、可继承、可链式属性访问、可当装饰器、
    也能安全地 await / async for / with —— 未实现的 API 不应把插件直接打崩。"""
    def _getattr_meta(cls, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type(str(cls.__name__) + "." + n)

    def _init(self, *a, **k):
        pass

    def _getattr_inst(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type(type(self).__name__ + "." + n)

    def _call_inst(self, *a, **k):
        # 1.7.442：诊断——桩对象被调用说明插件用到了垫片没实现的 API，
        # 调用结果会被静默丢掉（文件发送就是这样消失的）。把名字记下来。
        if not _MISSING_ATTRS or str(name) not in _MISSING_ATTRS:
            _note_missing_attr("调用桩 " + str(name))
        # 装饰器形态：@stub(...) 或 @(stub实例) → 原样返回被装饰对象
        if len(a) == 1 and not k and callable(a[0]):
            try:
                return a[0]
            except Exception:
                pass
        return _any_stub_type(str(name) + "()")

    async def _aiter_empty():
        if False:
            yield None

    def _await_self(self):
        if False:
            yield
        return self

    def _getitem(self, key):
        return _any_stub_type(str(name) + "[]")

    def _enter(self):
        return self

    def _exit(self, *a):
        return False

    async def _aenter(self):
        return self

    async def _aexit(self, *a):
        return False

    def _bool(self):
        return False

    def _len(self):
        return 0

    def _str(self):
        return ""

    def _int(self):
        return 0

    def _float(self):
        return 0.0

    def _call_meta(cls, *a, **k):
        # 单函数参数 = 当装饰器用，原样返回；否则按普通构造（不能用 cls() 会递归）
        if len(a) == 1 and not k and (
            inspect.isfunction(a[0]) or inspect.ismethod(a[0]) or inspect.iscoroutinefunction(a[0])
        ):
            return a[0]
        return type.__call__(cls, *a, **k)

    def _await_meta(cls):
        if False:
            yield
        return cls

    def _aiter_meta(cls):
        return _aiter_empty()

    def _iter_meta(cls):
        return iter(())

    def _enter_meta(cls):
        return cls

    def _exit_meta(cls, *a):
        return False

    async def _aenter_meta(cls):
        return cls

    async def _aexit_meta(cls, *a):
        return False

    def _bool_meta(cls):
        return False

    def _len_meta(cls):
        return 0

    def _getitem_meta(cls, key):
        return _any_stub_type(str(name) + "[]")

    safe = "".join(ch for ch in str(name) if ch.isalnum())[:24] or "Stub"
    meta = type(
        "M" + safe,
        (type,),
        {
            "__getattr__": _getattr_meta,
            "__call__": _call_meta,
            "__await__": _await_meta,
            "__aiter__": _aiter_meta,
            "__iter__": _iter_meta,
            "__enter__": _enter_meta,
            "__exit__": _exit_meta,
            "__aenter__": _aenter_meta,
            "__aexit__": _aexit_meta,
            "__bool__": _bool_meta,
            "__len__": _len_meta,
            "__getitem__": _getitem_meta,
        },
    )
    return meta(
        safe,
        (object,),
        {
            "__init__": _init,
            "__getattr__": _getattr_inst,
            "__call__": _call_inst,
            "__await__": _await_self,
            "__aiter__": lambda self: _aiter_empty(),
            "__iter__": lambda self: iter(()),
            "__getitem__": _getitem,
            "__enter__": _enter,
            "__exit__": _exit,
            "__aenter__": _aenter,
            "__aexit__": _aexit,
            "__bool__": _bool,
            "__len__": _len,
            "__str__": _str,
            "__int__": _int,
            "__float__": _float,
        },
    )


_STUB_LOGGED = set()


def _module_getattr_factory(mod_name):
    """模块级 __getattr__（PEP 562）：未知符号返回万能类，陌生插件 import 不再中断"""
    def _gm(name):
        if name.startswith("__"):
            raise AttributeError(name)
        # 1.7.242：同一符号只提示一次。插件每条消息都会反复取这些符号，
        # 原来每次都打 INFO，日志会被 "[stub] ... 未实现" 刷屏（用户实测一屏全是它）。
        key = "%s.%s" % (mod_name, name)
        if key not in _STUB_LOGGED:
            _STUB_LOGGED.add(key)
            logger.info("[stub] %s 未实现，返回占位类（后续不再重复提示）" % key)
        else:
            logger.debug("[stub] %s 未实现" % key)
        return _any_stub_type(name)
    return _gm


class _StubAstLoader:
    """astrbot.* 未知子模块的万能加载器（配合 _StubAstFinder）"""
    def create_module(self, spec):
        import types as _t
        m = _t.ModuleType(spec.name)
        m.__path__ = []   # 标记为包：可继续作父包
        m.__getattr__ = _module_getattr_factory(spec.name)
        return m

    def exec_module(self, module):
        pass


class _StubAstFinder:
    """sys.meta_path 兜底：任意未显式注册的 astrbot.* 模块动态创建为万能包。
    解决真实插件 import 未覆盖子模块（如 astrbot.api.message_components）时
    "'astrbot.api' is not a package"/ModuleNotFoundError 中断插件加载的问题。"""
    def find_spec(self, fullname, path=None, target=None):
        if fullname == "astrbot" or fullname.startswith("astrbot."):
            if fullname in sys.modules:
                return None
            import importlib.machinery
            return importlib.machinery.ModuleSpec(fullname, _StubAstLoader(), is_package=True)
        return None


_finder_installed = False


def _install_meta_finder():
    global _finder_installed
    if _finder_installed:
        return
    _finder_installed = True
    try:
        sys.meta_path.insert(0, _StubAstFinder())
    except Exception:
        pass


# ---------------------------------------------------------------- LLM 桥（1.7.88：插件自带 LLM）
# Kotlin 侧把 Lite AI 池的对话配置注入这里；插件 context.llm_generate 直连 OpenAI 兼容接口。
_AI_BRIDGE = {"enabled": False, "baseUrl": "", "apiKey": "", "model": ""}


def set_ai_bridge(cfg_json):
    """PythonRuntime 注入 Lite AI 配置（每次对话前同步，配置改动即时生效）"""
    global _AI_BRIDGE
    try:
        d = json.loads(cfg_json or "{}")
        _AI_BRIDGE = {
            "enabled": bool(d.get("enabled")),
            "baseUrl": str(d.get("baseUrl") or "").strip(),
            "apiKey": str(d.get("apiKey") or "").strip(),
            "model": str(d.get("model") or "").strip(),
        }
        return "true"
    except Exception:
        return "false"


class _LLMResp:
    """LLMResponse 兼容对象：公开 role / completion_text / tools_call_name
    （真实插件消费面：getattr(response,"role")、completion_text、tools_call_name）"""
    def __init__(self, text, role="assistant"):
        self.role = role
        self.completion_text = text
        self.tools_call_name = None
        self.result = text

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return None  # 未知字段探测返回 None（比万能类更符合响应语义）


async def _llm_generate_impl(*, chat_provider_id=None, prompt=None, image_urls=None,
                             audio_urls=None, tools=None, system_prompt=None,
                             contexts=None, **kwargs):
    """context.llm_generate（对齐官方 4.5.7 签名）：走 Lite AI 池注入的 OpenAI 兼容配置。
    chat_provider_id 在 Lite 无 provider 体系——忽略并用桥配置；未配置时抛错（插件有 fallback）。"""
    if not _AI_BRIDGE.get("enabled") or not _AI_BRIDGE.get("baseUrl"):
        raise RuntimeError("本地桥：未配置 AI 对话（设置→API 配置或 AI 池分配对话条目）")
    msgs = []
    if system_prompt:
        msgs.append({"role": "system", "content": str(system_prompt)})
    for c in (contexts or []):
        try:
            if isinstance(c, dict):
                msgs.append({"role": str(c.get("role") or "user"), "content": str(c.get("content") or "")})
                continue
            role = str(getattr(c, "role", None) or "user")
            content = getattr(c, "content", None)
            if content is None:
                content = c
            if isinstance(content, list):  # Message.parts → 拼文本
                parts = []
                for pt in content:
                    t = getattr(pt, "text", None)
                    if t: parts.append(str(t))
                    elif isinstance(pt, str): parts.append(pt)
                content = "\n".join(parts)
            msgs.append({"role": role, "content": str(content)})
        except Exception:
            continue
    if prompt is not None:
        msgs.append({"role": "user", "content": str(prompt)})
    if not msgs:
        raise RuntimeError("本地桥：llm_generate 无可用消息")
    payload = {"model": _AI_BRIDGE["model"], "messages": msgs}
    # OpenAI 兼容透传（max_tokens/temperature/top_p 等）
    for k in ("max_tokens", "temperature", "top_p", "presence_penalty", "frequency_penalty"):
        if k in kwargs and kwargs[k] is not None:
            payload[k] = kwargs[k]
    # 1.7.256 修复：tools 原来收了参数却从不放进请求体（tools_call_name 永远 None）
    if tools:
        payload["tools"] = tools
        tc_choice = kwargs.get("tool_choice")
        payload["tool_choice"] = tc_choice if tc_choice else "auto"
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {"Content-Type": "application/json"}
    if _AI_BRIDGE["apiKey"]:
        headers["Authorization"] = "Bearer " + _AI_BRIDGE["apiKey"]
    url = _AI_BRIDGE["baseUrl"].rstrip("/") + ("/chat/completions" if not _AI_BRIDGE["baseUrl"].rstrip("/").endswith("/chat/completions") else "")
    req = urllib.request.Request(url, data=body, headers=headers, method="POST")

    def _call():
        """1.7.256：429/5xx/网络异常重试 3 次；非 JSON 响应给出响应片段而不是直接抛解析栈。"""
        last_err = None
        for attempt in range(3):
            try:
                with urllib.request.urlopen(req, timeout=60) as resp:
                    raw = resp.read().decode("utf-8", "replace")
                try:
                    return json.loads(raw)
                except ValueError:
                    last_err = RuntimeError("本地桥：LLM 非 JSON 响应：%s" % raw[:160])
            except urllib.error.HTTPError as e:
                snippet = ""
                try:
                    snippet = e.read().decode("utf-8", "replace")[:160]
                except Exception:
                    pass
                last_err = RuntimeError("本地桥：HTTP %s %s" % (e.code, snippet))
                if not (e.code == 429 or 500 <= e.code < 600):
                    raise last_err
            except Exception as e:
                last_err = e
            if attempt < 2:
                time.sleep(1.0 if attempt == 0 else 2.0)
        raise last_err if last_err else RuntimeError("本地桥：LLM 请求失败")

    loop = asyncio.get_event_loop()
    data = await loop.run_in_executor(None, _call)  # 网络 IO 不阻塞事件循环
    choices = data.get("choices") or []
    if not choices:
        raise RuntimeError("本地桥：LLM 返回无 choices（%s）" % str(data.get("error") or data)[:160])
    ch = choices[0]
    msg = ch.get("message") or {}
    text = msg.get("content")
    if text is None:
        text = ch.get("text") or ""
    resp_obj = _LLMResp(str(text or ""), str(msg.get("role") or "assistant"))
    # 1.7.256：解析工具调用（tool_calls），填 tools_call_name / tools_call_args
    tcs = msg.get("tool_calls") or []
    if tcs:
        fn = (tcs[0].get("function") or {})
        resp_obj.tool_calls = tcs
        resp_obj.tools_call_name = fn.get("name")
        try:
            resp_obj.tools_call_args = json.loads(fn.get("arguments") or "{}")
        except Exception:
            resp_obj.tools_call_args = fn.get("arguments")
    return resp_obj


def _plugin_ctx_llm_generate(self, **kwargs):
    """绑定到 _PluginCtx 的 async 包装（插件侧 await context.llm_generate(...)）"""
    return _llm_generate_impl(**kwargs)


# ---------------------------------------------------------------- LLM 工具注册表（1.7.298）
_LLM_TOOLS = {}  # name -> 工具包装对象（保留 name/description/parameters/handler_module_path）


class _LLMToolWrapper:
    """官方 LLM 工具的最小形态。

    1.7.315：记忆面板 initialize 会通过 context.get_llm_tool_manager().get_func(name)
    读取 tool.handler_module_path 并覆盖 tool.parameters（把工具 schema 改小）。
    裸函数没有这些属性 → 旧版直接 AttributeError，整个插件初始化降级为不可用。
    """
    def __init__(self, fn=None, name="", description="", parameters=None):
        self.handler = fn
        self.name = str(name or getattr(fn, "__name__", "tool") or "tool")
        self.description = str(description or getattr(fn, "__doc__", "") or "")
        self.parameters = parameters if isinstance(parameters, dict) else {
            "type": "object",
            "properties": {},
        }
        self.handler_module_path = str(getattr(fn, "__module__", "") or "")

    def __call__(self, *a, **k):
        if callable(self.handler):
            return self.handler(*a, **k)
        raise TypeError("tool %s 没有可调用的 handler" % self.name)


class _LLMToolManager:
    """context.get_llm_tool_manager() 的最小实现（对齐官方 LLMToolManager 常用读取）。"""
    def get_func(self, name=None, *a, **k):
        return _LLM_TOOLS.get(str(name))

    def get_tool(self, name=None, *a, **k):
        return _LLM_TOOLS.get(str(name))

    def get_tools(self, *a, **k):
        return list(_LLM_TOOLS.values())

    def add_tool(self, tool=None, *a, **k):
        if tool is None:
            return None
        obj = tool if _is_tool_like(tool) else _LLMToolWrapper(tool)
        _LLM_TOOLS[str(getattr(obj, "name", "") or type(tool).__name__)] = obj

    def add_func(self, fn=None, name=None, *a, **k):
        if fn is not None:
            self.add_tool(_LLMToolWrapper(fn, name or ""))

    def remove_tool(self, name=None, *a, **k):
        if name is not None:
            _LLM_TOOLS.pop(str(name), None)
        for item in a:
            _LLM_TOOLS.pop(str(getattr(item, "name", item)), None)

    def remove_func(self, name=None, *a, **k):
        if name is not None:
            _LLM_TOOLS.pop(str(name), None)


_LLM_TOOL_MANAGER = _LLMToolManager()


def _is_tool_like(obj):
    """已经是工具对象（真实定义过 name/parameters/handler_module_path 之一）就不再包。"""
    try:
        d = getattr(obj, "__dict__", None)
        return isinstance(d, dict) and (
            "parameters" in d or "handler_module_path" in d or "name" in d
        )
    except Exception:
        return False


def get_llm_tools():
    """暴露已注册的 LLM 工具（调试/AI 桥注入用）。"""
    return dict(_LLM_TOOLS)


def _params_from_handler(fn):
    """@filter.llm_tool 未显式给 parameters 时，从函数签名推导一份最小 schema。"""
    props, required = {}, []
    try:
        sig = inspect.signature(fn)
        for pname, p in sig.parameters.items():
            if pname in ("self", "cls"):
                continue
            if p.kind in (p.VAR_POSITIONAL, p.VAR_KEYWORD):
                continue
            t = "string"
            ann = p.annotation
            if ann is int:
                t = "integer"
            elif ann is float:
                t = "number"
            elif ann is bool:
                t = "boolean"
            elif ann is dict:
                t = "object"
            elif ann is list:
                t = "array"
            props[pname] = {"type": t, "description": pname}
            if p.default is inspect.Parameter.empty:
                required.append(pname)
    except Exception:
        pass
    return {"type": "object", "properties": props, "required": required}


def list_llm_tools_json(ids_json="[]"):
    """Kotlin AI 工具桥：先确保 ids 对应插件已导入（注册 @filter.llm_tool），
    再返回 [{name, description, parameters}]。"""
    try:
        ids = json.loads(ids_json or "[]")
    except Exception:
        ids = []
    for pid in ids if isinstance(ids, list) else []:
        try:
            base = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), pid)
            _import_plugin(pid, base)
        except Exception:
            pass
    out = []
    for name, obj in list(_LLM_TOOLS.items()):
        try:
            params = getattr(obj, "parameters", None)
            handler = getattr(obj, "handler", None)
            if not isinstance(params, dict) or not params.get("properties"):
                params = _params_from_handler(handler)
            out.append({
                "name": str(name),
                "description": str(getattr(obj, "description", "") or "")[:800],
                "parameters": params,
            })
        except Exception:
            continue
    return json.dumps(out, ensure_ascii=False, default=str)


def call_llm_tool(name, args_json):
    """Kotlin AI 工具桥：按官方协议 kwargs 调用插件注册的工具，返回 {ok,result|error}。"""
    obj = _LLM_TOOLS.get(str(name))
    if obj is None:
        return json.dumps({"ok": "false", "error": "tool not found: %s" % name}, ensure_ascii=False)
    try:
        args = json.loads(args_json or "{}")
        if not isinstance(args, dict):
            args = {}
        handler = getattr(obj, "handler", None) or obj
        res = _await_if_needed(handler(**args))
        if isinstance(res, (dict, list)):
            text = json.dumps(res, ensure_ascii=False, default=str)
        else:
            text = str(res)
        return json.dumps({"ok": "true", "result": text[:20000]}, ensure_ascii=False)
    except Exception:
        return json.dumps(
            {"ok": "false", "error": _format_import_error(traceback.format_exc())},
            ensure_ascii=False,
        )


def _llm_tool_deco(*a, **k):
    """@filter.llm_tool(name=...) —— 给函数打标并登记到注册表（兼容带/不带括号两种写法）。"""
    name = k.get("name")
    desc = k.get("description")
    if len(a) == 1 and isinstance(a[0], str):
        name = a[0]

    def d(fn):
        fn._astr_llm_tool = True
        tool_name = name or getattr(fn, "__name__", "tool")
        try:
            _LLM_TOOLS[str(tool_name)] = _LLMToolWrapper(fn, tool_name, desc or "")
        except Exception:
            pass
        return fn
    if len(a) == 1 and not k and callable(a[0]):
        return d(a[0])
    return d


# ---------------------------------------------------------------- Hook 体系（1.7.88：on_llm_request/on_llm_response 等）
_HOOK_KINDS = ("on_llm_request", "on_llm_response", "on_decorating_result",
               "on_waiting_llm_request", "on_agent_begin", "on_agent_done",
               "on_using_llm_tool", "on_llm_tool_respond",
               "after_message_sent", "on_plugin_error",
               # 1.7.322：市场 Top1000 中 on_astrbot_loaded 67 个、on_platform_loaded 20 个；
               # 旧版落到万能 stub（装饰器原样返回、不登记），插件初始化逻辑永远不执行。
               "on_astrbot_loaded", "on_platform_loaded")


def _hook_factory(kind):
    """filter.on_llm_request() 等 hook 装饰器工厂：打 _astr_hook 标（收集进 hook_kinds）"""
    def deco(*a, **k):
        def d(fn):
            fn._astr_hook = kind
            return fn
        # 支持两种形态：@filter.on_llm_request() 与 @filter.on_llm_request
        if len(a) == 1 and not k and callable(a[0]):
            return d(a[0])
        return d
    return deco


# _FilterMod 类体定义早于本处（模块级后置绑定 hook 装饰器）
for _hk in _HOOK_KINDS:
    setattr(_FilterMod, _hk, staticmethod(_hook_factory(_hk)))
_FilterMod.llm_tool = staticmethod(_llm_tool_deco)  # 1.7.298：真正登记工具元数据


class _SimpleTool:
    """hook 里的 tool 参数形态（官方 on_using_llm_tool / on_llm_tool_respond 会传工具对象）。"""

    def __init__(self, name="", description=""):
        self.name = str(name or "")
        self.description = str(description or "")


class _SimplePlugin:
    """hook 里的 plugin 参数形态。"""

    def __init__(self, name=""):
        self.name = str(name or "")
        self.plugin_name = self.name

    def __str__(self):
        return self.name


class _TextPart:
    """ProviderRequest.extra_user_content_parts 的最小元素（对齐官方 TextPart）。"""

    def __init__(self, text=""):
        self.text = str(text or "")
        self._is_temp = False

    def mark_as_temp(self, *a, **k):
        self._is_temp = True
        return self

    def __str__(self):
        return self.text


class _LLMRequest:
    """ProviderRequest 的最小可用形态：system_prompt / contexts / prompt / extra_user_content_parts。

    1.7.323：旧版 hook 第二个参数传的是空字符串，插件 `req.system_prompt += ...`
    或 `req.contexts` 读取直接 AttributeError；这里提供真对象，并在 hook 结束后
    把修改同步回消息列表（Kotlin 侧继续用 payload.msgs）。
    """

    def __init__(self, messages):
        self.messages = [dict(m) for m in (messages or []) if isinstance(m, dict)]
        self.system_prompt = "\n\n".join(
            str(m.get("content") or "") for m in self.messages if m.get("role") == "system"
        )
        self.contexts = [
            {"role": str(m.get("role") or "user"), "content": m.get("content") or ""}
            for m in self.messages
            if m.get("role") != "system"
        ]
        self.prompt = ""
        for m in reversed(self.contexts):
            if m.get("role") == "user":
                self.prompt = str(m.get("content") or "")
                break
        self.extra_user_content_parts = []
        # 插件常读的其它字段（没有真实值，给空/None，避免 AttributeError）
        self.image_urls = []
        self.audio_urls = []
        self.func_tool = None
        self.model = ""
        self.session_id = ""
        self.conversation = None
        self.system_prompt_has_dynamic = False

    def __str__(self):
        return self.prompt

    def export_messages(self):
        """请求对象 → 消息列表（system_prompt / contexts / prompt / extra parts 合并）。"""
        out = []
        if str(self.system_prompt or "").strip():
            out.append({"role": "system", "content": str(self.system_prompt)})
        for m in (self.contexts or []):
            if isinstance(m, dict):
                out.append({"role": str(m.get("role") or "user"), "content": m.get("content") or ""})
        if self.prompt:
            for m in reversed(out):
                if m.get("role") == "user":
                    m["content"] = self.prompt
                    break
            else:
                out.append({"role": "user", "content": self.prompt})
        extra = []
        for part in (self.extra_user_content_parts or []):
            text = getattr(part, "text", None)
            if text is None and isinstance(part, dict):
                text = part.get("text")
            if text:
                extra.append(str(text))
        if extra:
            for m in reversed(out):
                if m.get("role") == "user":
                    m["content"] = str(m.get("content") or "") + "\n" + "\n".join(extra)
                    break
            else:
                out.append({"role": "user", "content": "\n".join(extra)})
        return out


class _LLMResponse:
    """LLMResponse 的最小可用形态：插件改 completion_text 即可改写最终回复。"""

    def __init__(self, text=""):
        self.completion_text = str(text or "")
        self.raw_completion = self.completion_text
        self.result_chain = None
        self.reasoning_content = ""
        self.id = ""
        self.usage = None

    def __str__(self):
        return self.completion_text


class _RunContext:
    """Agent run_context 的最小形态（on_agent_begin / on_agent_done）。"""

    def __init__(self):
        self.messages = []
        self.run_end_reason = "completed"
        self.run_error = None
        self.context = None
        self.agent = None
        self.tool_calls = []


class _ToolTextContent:
    def __init__(self, text=""):
        self.type = "text"
        self.text = str(text or "")

    def __str__(self):
        return self.text


class _ToolResult:
    """MCP CallToolResult 的最小形态（on_llm_tool_respond 的 tool_result）。"""

    def __init__(self, text=""):
        self.content = [_ToolTextContent(text)]
        self.isError = False
        self.is_error = False

    def __str__(self):
        return "".join(str(getattr(c, "text", "")) for c in self.content)


class _EventResult:
    """event.get_result() 的最小形态：装饰链 chain（on_decorating_result）。"""

    def __init__(self, text=""):
        self.result_content = str(text or "")
        self.chain = [_Plain(self.result_content)] if self.result_content else []
        self.is_llm_result = True
        self.use_t2i = False
        self.use_tts = False

    def get_text(self):
        out = []
        for c in (self.chain or []):
            if isinstance(c, _Plain):
                out.append(str(c.text))
            elif isinstance(c, str):
                out.append(c)
            elif isinstance(c, dict):
                out.append(str(c.get("text") or ""))
        return "".join(out)


class _HookEvent(_Event):
    """hook 事件：可改写 messages（LLM 请求）或 text（LLM 响应）；
    兼容 event 常用读取（message/pure_str/sender/session）与 event.get_result().chain。"""
    def __init__(self, payload):
        super().__init__(str(payload.get("text") or ""), session=str(payload.get("session") or ""))
        self.messages = [dict(m) for m in (payload.get("msgs") or []) if isinstance(m, dict)]
        self.result_text = str(payload.get("text") or "")
        # 工具类 hook 的上下文字段（on_using_llm_tool / on_llm_tool_respond）
        self.tool = _SimpleTool(payload.get("tool"), payload.get("tool_desc"))
        self.tool_args = payload.get("tool_args") if isinstance(payload.get("tool_args"), dict) else {}
        self.tool_result = payload.get("tool_result")
        self.error = payload.get("error")
        self.plugin = _SimplePlugin(payload.get("plugin"))
        self._extras = {}
        self._result = None

    def get_result(self, *a, **k):
        if self._result is None:
            self._result = _EventResult(self.result_text)
        return self._result

    def set_result(self, result, *a, **k):
        self._result = result

    def get_extra(self, key, default=None, *a, **k):
        return self._extras.get(key, default)

    def set_extra(self, key, value, *a, **k):
        self._extras[key] = value

    def get_extra_keys(self, *a, **k):
        return list(self._extras.keys())

    def clear_extra(self, *a, **k):
        self._extras.clear()

    def export(self):
        out = {"session": getattr(self.session, "name", str(self.session))}
        if self.messages:
            out["msgs"] = self.messages
        new_text = self.result_text if self.result_text != self.text else self.text
        out["text"] = new_text
        return out


def _hook_attempts_for_tool(handler, ev, payload, kind):
    """工具类 hook 的调用尝试（按官方签名从多到少回退）。"""
    tool = _SimpleTool(payload.get("tool"), payload.get("tool_desc"))
    args = payload.get("tool_args") if isinstance(payload.get("tool_args"), dict) else {}
    if kind == "on_using_llm_tool":
        seq = [
            lambda: handler(ev, tool, args),
            lambda: handler(ev, tool),
            lambda: handler(ev),
        ]
    else:  # on_llm_tool_respond
        result = _ToolResult(str(payload.get("tool_result") or ""))
        seq = [
            lambda: handler(ev, tool, args, result),
            lambda: handler(ev, tool, args),
            lambda: handler(ev, tool),
            lambda: handler(ev),
        ]
    seq.append(lambda: handler())
    return seq


def _hook_calls(kind, handler, ev, payload, req, resp, run_ctx):
    """按官方 hook 签名构造调用尝试；TypeError 时自动降级到更少参数。"""
    if kind == "on_llm_request":
        return [lambda: handler(ev, req), lambda: handler(ev), lambda: handler()]
    if kind == "on_llm_response":
        return [lambda: handler(ev, resp), lambda: handler(ev), lambda: handler()]
    if kind == "on_agent_begin":
        return [lambda: handler(ev, run_ctx), lambda: handler(ev), lambda: handler()]
    if kind == "on_agent_done":
        return [
            lambda: handler(ev, run_ctx, resp),
            lambda: handler(ev, run_ctx),
            lambda: handler(ev),
            lambda: handler(),
        ]
    if kind == "on_plugin_error":
        # 官方：event, plugin_name, handler_name, error, traceback_text
        plugin_name = str(payload.get("plugin") or "")
        handler_name = str(payload.get("handler") or "")
        error = payload.get("error") or ""
        tb_text = str(payload.get("traceback") or "")
        return [
            lambda: handler(ev, plugin_name, handler_name, error, tb_text),
            lambda: handler(ev, plugin_name, error),
            lambda: handler(ev, _SimplePlugin(plugin_name), error),
            lambda: handler(ev),
            lambda: handler(),
        ]
    if kind in ("on_using_llm_tool", "on_llm_tool_respond"):
        return _hook_attempts_for_tool(handler, ev, payload, kind)
    return _attempts_for(handler, ev, "")


def run_plugin_hooks(kind, payload_json):
    """Kotlin 接线入口：对全部已加载（并按 ids 确保 import）的插件跑指定 kind 的 hook。
    payload: {"ids":[...], "text":..., "session":..., "msgs":[{role,content}...],
              "tool":..., "tool_args":{...}, "tool_result":..., "plugin":..., "handler":...,
              "error":..., "traceback":...}
    返回: {"ok":"true","payload":{改写后}}；hook 异常逐个隔离不影响其它插件。"""
    try:
        payload = json.loads(payload_json or "{}")
    except Exception:
        payload = {}
    ids = payload.get("ids") or []
    import_errors = {}
    for pid in ids:
        try:
            base = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), pid)
            _import_plugin(pid, base)
            reg = _REGISTRY.get(pid) or {}
            if reg.get("import_error"):
                import_errors[pid] = str(reg["import_error"])[:200]
        except Exception:
            pass
    ev = _HookEvent(payload)
    req = _LLMRequest(ev.messages) if kind == "on_llm_request" else None
    resp = _LLMResponse(ev.result_text) if kind in ("on_llm_response", "on_agent_done") else None
    run_ctx = _RunContext() if kind in ("on_agent_begin", "on_agent_done") else None
    ran = 0
    for pid in ids:
        reg = _REGISTRY.get(pid) or {}
        for h in list((reg.get("hook_kinds") or {}).get(kind, [])):
            try:
                for call in _hook_calls(kind, h, ev, payload, req, resp, run_ctx):
                    try:
                        _await_if_needed(call())
                        ran += 1
                        break
                    except TypeError:
                        continue
            except Exception:
                logger.warning("[hook] %s %s 执行失败: %s" % (pid, kind, traceback.format_exc(limit=1)))
    if kind == "on_llm_request" and req is not None:
        ev.messages = req.export_messages()
    if kind in ("on_llm_response", "on_agent_done") and resp is not None:
        ev.result_text = resp.completion_text
    if kind == "on_decorating_result":
        ev.result_text = ev.get_result().get_text()
    out = {"ok": "true", "payload": ev.export(), "ran": ran}
    if import_errors:
        out["import_errors"] = import_errors
    return json.dumps(out, ensure_ascii=False, default=str)


def _fire_plugin_error(pid, ev, err, handler_name="", tb_text=""):
    """插件 handler 抛异常时触发该插件注册的 on_plugin_error hook（官方 5 参数）。"""
    try:
        reg = _REGISTRY.get(pid) or {}
        hooks = list((reg.get("hook_kinds") or {}).get("on_plugin_error", []))
        if not hooks:
            return
        payload = {
            "plugin": pid,
            "handler": str(handler_name or ""),
            "error": str(err),
            "traceback": str(tb_text or ""),
        }
        for h in hooks:
            for call in _hook_calls("on_plugin_error", h, ev, payload, None, None, None):
                try:
                    _await_if_needed(call())
                    break
                except TypeError:
                    continue
                except Exception:
                    break
    except Exception:
        pass


class _AwaitableDict(dict):
    """既可同步读（dict 行为）又可 `await`（插件两种写法都兼容：payload = request.get_json()
    / payload = await request.get_json()——1.7.102 实证 POST 接口批量炸 'await dict'）"""
    def __await__(self):
        async def _self():
            return self
        return _self().__await__()


def _register_web_api(route, view_handler, methods=None, desc=""):
    """context.register_web_api（对齐官方 register_web_api）：同 route+methods 替换，全局注册表"""
    try:
        ms = [str(m).upper() for m in (methods or ["GET"])]
        rt = str(route)
        for i, api in enumerate(_WEB_APIS):
            if api[0] == rt and api[2] == ms:
                _WEB_APIS[i] = (rt, view_handler, ms, str(desc or ""), _current_plugin_id or "")
                return
        _WEB_APIS.append((rt, view_handler, ms, str(desc or ""), _current_plugin_id or ""))
        logger.debug("[web] 注册 API: %s %s" % (",".join(ms), rt))
    except Exception:
        logger.error("register_web_api 失败: %s" % traceback.format_exc(limit=2))


def _route_regex(route):
    """/p/items/<id> → ^/p/items/(?P<id>[^/]+)$；<path:x> → (?P<x>.*)；
    1.7.298：补 Quart 转换器 <int:id>/<float:x>/<uuid:x>/<string:x>。"""
    parts = []
    pos = 0
    conv_re = {
        "int": r"\d+", "float": r"[+-]?\d+(?:\.\d+)?",
        "uuid": r"[0-9a-fA-F-]{36}", "path": r".*", "string": r"[^/]+",
    }
    for m in re.finditer(r"<(?:(int|float|uuid|path|string):)?([A-Za-z_][A-Za-z0-9_]*)>", route):
        parts.append(re.escape(route[pos:m.start()]))
        conv, name = m.group(1) or "string", m.group(2)
        parts.append("(?P<%s>%s)" % (name, conv_re[conv]))
        pos = m.end()
    parts.append(re.escape(route[pos:]))
    return re.compile("^" + "".join(parts) + "$")


def _coerce(v):
    """存储的字符串配置值 → Python 真类型（"true"→True、"[1,2]"→list、"3"→3）。
    保守策略：前导零数字保持字符串（"007" 不变），JSON 解析失败保持原串。"""
    if not isinstance(v, str):
        return v
    s = v.strip()
    if s == "true":
        return True
    if s == "false":
        return False
    if s[:1] in ("[", "{"):
        try:
            return json.loads(s)
        except Exception:
            pass
    if re.fullmatch(r"-?\d+", s):
        try:
            if str(int(s)) == s:
                return int(s)
        except Exception:
            pass
    if re.fullmatch(r"-?\d+\.\d+", s):
        try:
            if str(float(s)) == s:
                return float(s)
        except Exception:
            pass
    return v


def _maybe_json_val(v):
    """配置字符串 → Python 对象：file/list/dict/template_list 在 Lite 存的是 JSON 文本，
    AstrBot 官方传给插件的是 list/dict，这里还原，避免插件对字符串做 for/dict.get 崩。"""
    if isinstance(v, str):
        s = v.strip()
        if len(s) >= 2 and ((s[0] == "[" and s[-1] == "]") or (s[0] == "{" and s[-1] == "}")):
            try:
                return json.loads(s)
            except Exception:
                return v
    return v


def _expand_nested(flat):
    """扁平 "组.子" 键 → 嵌套 dict（1.7.89）：插件按 AstrBot 4.x 结构读 config[组][子]。
    无点号的键原样保留（兼容旧扁平配置与非分组字段）。"""
    out = {}
    for k, v in (flat or {}).items():
        ks = str(k)
        val = _maybe_json_val(v)
        if "." in ks:
            group, _, sub = ks.partition(".")
            g = out.setdefault(group, {})
            if isinstance(g, dict):
                g[sub] = val
        else:
            out[ks] = val
    return out


def _cfg_to_stored(d):
    """Python 配置值 → 存储字符串（写回 plugin.json config 的格式）。
    1.7.89：嵌套 dict 递归展平为 "组.子" 键（与展开转换的 key 形态对齐，roundtrip 一致）。"""
    out = {}

    def walk(prefix, obj):
        for k, v in obj.items():
            key = (prefix + "." + str(k)) if prefix else str(k)
            if isinstance(v, dict):
                walk(key, v)
            elif isinstance(v, bool):
                out[key] = "true" if v else "false"
            elif isinstance(v, list):
                out[key] = json.dumps(v, ensure_ascii=False)
            elif v is None:
                out[key] = ""
            else:
                out[key] = str(v)

    walk("", d or {})
    return out


class _CtxConfig(dict):
    """插件配置容器（AstrBotConfig 兼容：dict + save_config()）。
    save_config() 或直接改键都会被 call_web_api 检测到，变更随响应写回 Lite 存储。"""
    def __init__(self, pid, data=None):
        super().__init__()
        self._pid = pid
        self._dirty = False
        for k, v in (data or {}).items():
            super().__setitem__(k, v)

    def __setitem__(self, k, v):
        self._dirty = True
        super().__setitem__(k, v)

    def __delitem__(self, k):
        self._dirty = True
        return super().__delitem__(k)

    def update(self, *a, **k):
        self._dirty = True
        return super().update(*a, **k)

    def setdefault(self, *a, **k):
        self._dirty = True
        return super().setdefault(*a, **k)

    def clear(self):
        self._dirty = True
        return super().clear()

    def __getattr__(self, n):
        """点号访问配置键（官方 AstrBotConfig 语义：config.key == config["key"]）。
        不存在的键抛 AttributeError，保持 hasattr(config, key) 语义正确；
        下划线开头直接抛，避免破坏 pickle/introspection。"""
        if n.startswith("_") or n not in self:
            raise AttributeError(n)
        return self.get(n)

    def __setattr__(self, n, v):
        """config.key = value 等价于 config["key"] = value，并触发保存（官方语义）。"""
        if n.startswith("_"):
            object.__setattr__(self, n, v)
        else:
            self[n] = v

    def save_config(self, *a, **k):
        self._dirty = True

    async def save_config_async(self, *a, **k):
        """官方 AstrBotConfig.save_config_async：异步保存，Lite 下仅置脏标记随响应写回。"""
        self._dirty = True

    def pop(self, *a, **k):
        self._dirty = True
        return super().pop(*a, **k)


class _MessageSession:
    """astrbot.core.platform.message_session.MessageSession（1.7.297）。

    插件用它做安全分组 UMO 校验：MessageSession.from_str("平台:会话") → 需有
    platform_id/session_id 属性，且 str(session) 能还原完整 UMO。
    """
    def __init__(self, platform_id="", session_id="", *a, **k):
        self.platform_id = str(platform_id)
        self.session_id = str(session_id)

    @classmethod
    def from_str(cls, value):
        s = str(value).strip()
        # UMO 形如 "aiocqhttp:GroupMessage:123" / "wecom:123"，第一段为平台实例，其余为会话 ID
        if not s or ":" not in s:
            raise ValueError("无效 UMO")
        platform, rest = s.split(":", 1)
        if not platform.strip() or not rest.strip():
            raise ValueError("无效 UMO")
        return cls(platform.strip(), rest.strip())

    def __str__(self):
        return "%s:%s" % (self.platform_id, self.session_id)


    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("MessageSession." + n)


class _FunctionTool:
    """astrbot.api.FunctionTool（1.7.297）：插件工具基类，供 subclass 继承。"""
    def __init__(self, *a, **k):
        pass

    def __getattr__(self, n):
        if n.startswith("__"):
            raise AttributeError(n)
        return _any_stub_type("FunctionTool." + n)


# ---- 旧式插件配置 API（1.7.298）：astrbot.core.star.config 的 load/put/update ----
_LEGACY_PLUGIN_CONFIG = {}  # plugin_name -> dict（进程内，Lite 无磁盘配置中心）


def _legacy_load_config(plugin_name, *a, **k):
    """官方 load_config：读插件配置 dict；老插件常写 config = load_config("myplugin")。
    优先读 dispatch 注入的 _PENDING_CFG（扁平键），否则返回进程内缓存。"""
    if not plugin_name:
        return {}
    cfg = dict(_PENDING_CFG.get(str(plugin_name)) or {})
    if cfg:
        return _expand_nested(cfg)
    return dict(_LEGACY_PLUGIN_CONFIG.get(str(plugin_name)) or {})


def _legacy_put_config(plugin_name, config, *a, **k):
    """官方 put_config：写回插件配置。Lite 下写进程内缓存，避免调用方 KeyError/AttributeError。"""
    _LEGACY_PLUGIN_CONFIG[str(plugin_name)] = dict(config) if isinstance(config, dict) else {}
    return None

def _legacy_update_config(plugin_name, key, value, *a, **k):
    """官方 update_config：更新单个配置项。"""
    cfg = _LEGACY_PLUGIN_CONFIG.setdefault(str(plugin_name), {})
    cfg[key] = value
    return None


class _ABConfig(_CtxConfig):
    """AstrBotConfig 官方语义 = **dict 子类**（插件源码注释实证："AstrBotConfig is a dict
    subclass with runtime locks"）。旧 stub 是空类 → 插件迭代 AstrBotConfig(...) 时
    'object is not iterable' 直接崩（1.7.109 真机实证 companion 全部 /page API 失败根因）。
    构造兼容：AstrBotConfig(dict) / AstrBotConfig() / AstrBotConfig(**kwargs)。"""
    def __init__(self, data=None, schema=None, **kwargs):
        # 1.7.298：官方 AstrBotConfig(schema=...) 用 schema 推导默认值打底，用户数据覆盖。
        merged = _schema_to_defaults(schema) if schema else {}
        if isinstance(data, dict):
            merged.update(data)
        merged.update(kwargs)
        super().__init__("", merged)


# 实例化前由 dispatch/call_web_api 预置：pid -> coerce 后配置（构造器 config 参数用）
_PENDING_CFG = {}


def _schema_to_defaults(schema):
    """1.7.298：把官方 _conf_schema.json 的分组 schema 转成 {分组: {字段: 默认值}}。

    供 AstrBotConfig(schema=...) 与文件版 _default_config_from_schema 共用。
    对齐官方 AstrBotConfig._config_schema_to_default_config（DEFAULT_VALUE_MAP 推导）。
    """
    defaults = {}
    if not isinstance(schema, dict):
        return defaults
    for group, gdef in schema.items():
        if not isinstance(gdef, dict):
            continue
        # 官方 schema 支持"顶层对象"（字段直接在根，无 items 包裹）与分组对象两种形态
        items = gdef.get("items") if "items" in gdef else gdef
        if (not isinstance(items, dict)) or ("type" in gdef and gdef.get("type") not in (None, "object")):
            continue
        group_defaults = {}
        for key, spec in items.items():
            if not isinstance(spec, dict):
                continue
            if "default" in spec:
                group_defaults[key] = spec["default"]
            else:
                t = spec.get("type")
                # 官方 DEFAULT_VALUE_MAP：object 递归 items，list→[]，bool→False，数值→0，其余→""
                if t == "object" and isinstance(spec.get("items"), dict):
                    group_defaults[key] = _schema_to_defaults({key: spec})[key]
                elif t == "list":
                    group_defaults[key] = []
                elif t in ("file", "template_list"):
                    group_defaults[key] = []
                elif t in ("dict", "object"):
                    group_defaults[key] = {}
                elif t == "bool":
                    group_defaults[key] = False
                elif t in ("int", "float", "number"):
                    group_defaults[key] = 0
                else:
                    group_defaults[key] = ""
        if group_defaults:
            defaults[group] = group_defaults
    return defaults


def _default_config_from_schema(pid):
    """1.7.297：读插件 _conf_schema.json，为每个分组构建 {字段: default} 默认配置。

    AstrBot 4.x 新版插件（画境拾珍等）把配置拆成六个分组，代码直接 config.get("content_dedupe")
    要求 dict；用户未保存配置时 shim 传入空 dict → group=None → 插件 initialize 抛
    "安全配置分组无效" → 所有 Web API 路由注册中断（全 404）。这里补出结构完整的默认值。
    """
    reg = _REGISTRY.get(pid) or {}
    root = reg.get("_root")
    if not root:
        return {}
    try:
        import json as _json
        schema_path = os.path.join(root, "_conf_schema.json")
        if not os.path.isfile(schema_path):
            return {}
        # 1.7.298：官方用 utf-8-sig 读取（容忍 BOM），这里对齐避免带 BOM 的 schema 解析失败
        with open(schema_path, "r", encoding="utf-8-sig") as _f:
            schema = _json.load(_f)
        defaults = _schema_to_defaults(schema)
        # 1.7.307：Lite 目标设备内存有限，插件若提供 performance.enabled（低配/性能模式）开关，
        # 默认开启——例如陪伴小屋的 3D 页面会撑崩 WebView 渲染进程（实测 didCrash=true）。
        # 用户仍可在插件配置里显式关闭（用户已保存的值优先于这里的默认值）。
        perf = defaults.get("performance")
        if _FORCE_PERF_MODE and isinstance(perf, dict) and perf.get("enabled") is False:
            perf["enabled"] = True
            _capture_log("[config] %s：默认开启性能模式（Lite 低内存 WebView）" % pid)
        return defaults
    except Exception:
        return {}


def _pending_config(pid):
    # 存储为扁平 "组.子"，出参展开为嵌套（插件按 AstrBot 4.x 结构读）
    user_cfg = _expand_nested(dict(_PENDING_CFG.get(pid) or {}))
    # 1.7.297：用插件 schema 默认值打底，用户已保存的分组/键覆盖之（深层合并）
    defaults = _default_config_from_schema(pid)
    if not defaults:
        return user_cfg
    merged = {g: dict(v) for g, v in defaults.items()}
    for g, gv in user_cfg.items():
        if isinstance(gv, dict) and isinstance(merged.get(g), dict):
            merged[g].update(gv)
        else:
            merged[g] = gv
    # 1.7.307：性能模式强制开启（Lite 内存受限）。安装转换会把 schema 默认值写进插件配置，
    # 用户配置里的 performance.enabled=false 会覆盖默认值，导致 3D 页面仍然加载并撑崩 WebView。
    perf = merged.get("performance")
    if _FORCE_PERF_MODE and isinstance(perf, dict) and "enabled" in perf and perf.get("enabled") is not True:
        perf["enabled"] = True
        _capture_log("[config] %s：已强制启用性能模式（Lite 低内存 WebView）" % pid)
    return merged


def _refresh_instance_config(pid, cfg):
    """把最新配置刷进已实例化插件的 self.config（保持引用；dict.__setitem__ 绕过脏标记）。"""
    inst = (_REGISTRY.get(pid) or {}).get("inst")
    if inst is None:
        return
    c = getattr(inst, "config", None)
    if isinstance(c, dict):
        c.clear()
        for k, v in (cfg or {}).items():
            dict.__setitem__(c, k, v)
        if isinstance(c, _CtxConfig):
            c._dirty = False
    else:
        inst.config = _CtxConfig(pid, dict(cfg or {}))


def _match_web_api(path, method):
    """匹配注册表：先全量（route 含插件名前缀）→ 再双方剥第一段（id≠包名兼容）。
    返回 (handler, path_values, pid)；不中返回 (None, None, None)"""
    for route, handler, methods, desc, pid in _WEB_APIS:
        if method.upper() not in methods:
            continue
        m = _route_regex(route).fullmatch(path)
        if m:
            return handler, m.groupdict(), pid
    # 兜底：路由/请求双方都剥掉第一段（插件 id 与注册包名不一致时）
    if path.count("/") >= 2:
        p2 = "/" + path.lstrip("/").split("/", 1)[1]
        for route, handler, methods, desc, pid in _WEB_APIS:
            if method.upper() not in methods:
                continue
            r = route if route.count("/") < 2 else "/" + route.lstrip("/").split("/", 1)[1]
            m = _route_regex(r).fullmatch(p2)
            if m:
                return handler, m.groupdict(), pid
    return None, None, None


def _resp_to_wire(r):
    """handler 返回值 → 桥接线格式 {ok, payload, status} / {ok:false, error}"""
    try:
        # 部分插件直接 return async_generator（未包 stream_response）——按 SSE 处理
        if hasattr(r, "__aiter__") and not isinstance(r, (str, bytes, dict, list)):
            hid = _register_stream(r)
            if hid:
                return {"ok": "true", "payload": None, "stream": hid,
                        "content_type": "text/event-stream", "status": 200}
        if isinstance(r, _WebResp):
            if r.kind == "json":
                b = r.body
                # 官方 bridge 规则：{status:"error"} 或 HTTP>=400 一律 reject
                if isinstance(b, dict) and b.get("status") == "error":
                    return {"ok": "false", "error": str(b.get("message") or "接口错误")}
                if int(r.status_code) >= 400:
                    err = b if not isinstance(b, (dict, list)) else json.dumps(b, ensure_ascii=False)
                    return {"ok": "false", "error": str(err)}
                return {"ok": "true", "payload": b, "status": int(r.status_code)}
            if r.kind == "file":
                # 1.7.322：真实文件下载（bridge.download）。只允许 app 数据根内的文件，
                # 防止插件把任意系统文件暴露给页面。
                p = os.path.realpath(str(r.body))
                root = os.path.realpath(_lite_files_root())
                if not os.path.isfile(p):
                    return {"ok": "false", "error": "文件不存在: %s" % os.path.basename(p)}
                if not (p == root or p.startswith(root + os.sep)):
                    return {"ok": "false", "error": "文件路径越界（仅允许 App 数据目录）"}
                try:
                    size = os.path.getsize(p)
                    if size > 512 * 1024 * 1024:
                        return {"ok": "false", "error": "文件超过 512MB"}
                except Exception:
                    pass
                return {
                    "ok": "true",
                    "payload": None,
                    "file_path": p,
                    "filename": str(r.filename or os.path.basename(p)),
                    "content_type": str(r.content_type or "application/octet-stream"),
                    "status": 200,
                }
            if r.kind == "stream":
                hid = _register_stream(r.body)
                if not hid:
                    return {"ok": "false", "error": "SSE 流创建失败（handler 未返回 async generator）"}
                return {
                    "ok": "true",
                    "payload": None,
                    "stream": hid,
                    "content_type": str(r.content_type or "text/event-stream"),
                    "status": int(r.status_code or 200),
                }
        if isinstance(r, tuple) and len(r) == 2:
            body, code = r
            try:
                code = int(code)
            except Exception:
                code = 200
            # 1.7.89+：(json_response(...), status) 元组——body 是 _WebResp 时递归合并状态，
            # 否则 error 会变成对象地址字符串（实证 6 个接口错误信息不可读）
            if isinstance(body, _WebResp):
                try:
                    body.status_code = code
                except Exception:
                    pass
                return _resp_to_wire(body)
            if isinstance(body, dict) and body.get("status") == "error":
                return {"ok": "false", "error": str(body.get("message") or "接口错误")}
            if code >= 400:
                return {"ok": "false", "error": str(body)}
            return {"ok": "true", "payload": body, "status": code}
        if isinstance(r, dict) and r.get("status") == "error":
            return {"ok": "false", "error": str(r.get("message") or "接口错误")}
        if r is None:
            return {"ok": "true", "payload": None, "status": 200}
        if isinstance(r, (dict, list, str, int, float, bool)):
            return {"ok": "true", "payload": r, "status": 200}
        return {"ok": "true", "payload": str(r), "status": 200}
    except Exception as e:
        return {"ok": "false", "error": "响应转换失败: %s" % e}


# API 调用串行锁（1.7.103）：设备首屏 5 个接口并发进 Python，插件共享状态（SQLite 连接等）
# 非线程安全 → handler 被插件自身 try/except 吞异常返回"服务内部错误"（PC 串行全部正常实证差异）。
# 全局串行化：插件接口都是毫秒级本地调用，排队无感。
# 1.7.256：改成可重入锁——聊天命令 dispatch 也要走这把锁（原来只有 Web API 加锁，
# 两边会同时改写全局 context.config 和插件实例状态）。RLock 防同一线程内嵌套调用死锁。
_WEB_CALL_LOCK = threading.RLock()


def call_web_api(ids_json, method, path, query_json="", body_json="", configs_json=""):
    """串行入口（1.7.103）：全部 Web API 调用经全局锁排队，消除插件共享状态并发竞态
    （真机首屏 5 并发 → handler 被插件自身 except 吞异常返回"服务内部错误"）。"""
    with _WEB_CALL_LOCK:
        return _call_web_api_locked(ids_json, method, path, query_json, body_json, configs_json)


def _call_web_api_locked(ids_json, method, path, query_json="", body_json="", configs_json=""):
    """WebView 桥入口：按插件注册表匹配并执行 Web API handler。

    Args:
        ids_json: 候选插件 id 列表 JSON（保证插件已 import）。
        method: HTTP 方法（GET/POST/...）。
        path: 请求路径，形如 /{pluginName}/{endpoint}。
        query_json: query 参数对象 JSON（值可为字符串或数组）。
        body_json: 请求体 JSON 文本；上传时为 {"__upload":{filename,content_type,data_b64}}。
        configs_json: {pid: {key: 存储字符串}} 插件配置（注入 context.config，
            handler 修改（含 save_config）后随响应附带 "config"，Kotlin 侧写回存储）。

    Returns:
        {"ok":"true","payload":...,"status":n} 或 {"ok":"false","error":...} 的 JSON 字符串；
        配置有变更时附带 "config"（存储字符串格式）与 "config_pid"。
    """
    try:
        ids = json.loads(ids_json or "[]")
    except Exception:
        ids = []
    import_errors = {}
    try:
        # 配置提前解析：实例化（register_web_api 副作用）前就要拿到 config 构造参数
        try:
            cfg_all = json.loads(configs_json or "{}")
        except Exception:
            cfg_all = {}
        # 确保候选插件已导入（注册表在 import 时填充）
        for pid in ids:
            raw = cfg_all.get(pid) or {}
            _PENDING_CFG[pid] = {k: _coerce(v) for k, v in raw.items()}
            base = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), pid)
            _import_plugin(pid, base)
            _refresh_instance_config(pid, _pending_config(pid))
            reg = _REGISTRY.get(pid) or {}
            if reg.get("import_error"):
                import_errors[pid] = str(reg["import_error"])[:1200]  # 1.7.296：摘要需容纳异常类名/消息+关键帧
        if not path.startswith("/"):
            path = "/" + path
        handler, path_values, route_pid = _match_web_api(path, method)
        if handler is None:
            return json.dumps({
                "ok": "false",
                "error": "未找到该路由: %s %s" % (method, path),
                "import_errors": import_errors,
            }, ensure_ascii=False)
        # 插件配置注入（与 dispatch 同机制，值按形态反转为真类型；"组.子" 展开为嵌套；
        # handler 可改可 save_config，变更经 _cfg_to_stored 展平写回）
        cfg_pid = route_pid or (ids[0] if ids else "")
        cfg_base = _expand_nested({k: _coerce(v) for k, v in (cfg_all.get(cfg_pid) or {}).items()})
        context.config = _CtxConfig(cfg_pid, cfg_base)
        # query / body
        try:
            qobj = json.loads(query_json or "{}")
        except Exception:
            qobj = {}
        query_pairs = []
        for k, v in (qobj or {}).items():
            if isinstance(v, list):
                for item in v:
                    query_pairs.append((str(k), str(item)))
            else:
                query_pairs.append((str(k), str(v)))
        body_bytes = b""
        form_pairs = []
        file_objs = []
        if body_json:
            try:
                bobj = json.loads(body_json)
            except Exception:
                bobj = None
            if isinstance(bobj, dict) and isinstance(bobj.get("__upload"), dict):
                up = bobj["__upload"]
                try:
                    data = base64.b64decode(up.get("data_b64") or "")
                except Exception:
                    data = b""
                file_objs.append(("file", _UploadFile(
                    up.get("filename"), up.get("content_type"), data, "file")))
                for fk, fv in (bobj.get("fields") or {}).items():
                    form_pairs.append((str(fk), str(fv)))
            elif isinstance(bobj, (dict, list)):
                body_bytes = json.dumps(bobj, ensure_ascii=False).encode("utf-8")
            elif isinstance(body_json, str):
                body_bytes = body_json.encode("utf-8", "replace")
        # 内容类型
        content_type = "application/json" if body_bytes else (
            "multipart/form-data" if file_objs else None)
        plugin_name = path.strip("/").split("/", 1)[0] or None
        req = _CtxReq(
            method=method.upper(), path=path, plugin_name=plugin_name, username=_LITE_ADMIN_USER,
            headers={"content-type": content_type} if content_type else {},
            cookies={}, content_type=content_type,
            path_params=path_values, query_pairs=query_pairs,
            body_bytes=body_bytes, form_pairs=form_pairs, file_objs=file_objs,
        )
        prev = getattr(_CtxReq._local, "req", None)
        _CtxReq._local.req = req
        try:
            r = _await_if_needed(handler(**path_values))
        finally:
            if prev is None:
                try:
                    del _CtxReq._local.req
                except Exception:
                    _CtxReq._local.req = None
            else:
                _CtxReq._local.req = prev
        # 1.7.309：性能模式兜底——插件内部配置可能被迁移/复制，status 仍报 false 时，
        # 页面会加载 3D 小屋并撑崩 WebView 渲染进程。对 host/performance 的响应直接改为启用。
        try:
            if _FORCE_PERF_MODE and str(path).rstrip("/").endswith("/host/performance"):
                body = None
                if isinstance(r, _WebResp) and r.kind == "json" and isinstance(r.body, dict):
                    body = r.body
                elif isinstance(r, dict):
                    body = r
                if isinstance(body, dict):
                    data = body.get("data")
                    if isinstance(data, dict) and data.get("enabled") is not True:
                        data["enabled"] = True
                        data["mode"] = "performance"
                        data["cottage_enabled"] = False
                        data["official_page_only"] = True
                        data["lite_page"] = True
                        data["heavy_management_routes"] = False
                        _capture_log("[web] 已强制启用插件页面性能模式（Lite 低内存）")
        except Exception:
            pass
        out = _resp_to_wire(r)
        # 配置变更检测：handler 调了 save_config() 或直接改键 → 附带存储格式配置，Kotlin 侧写回
        try:
            cur = context.config
            if isinstance(cur, _CtxConfig) and (cur._dirty or dict(cur) != cfg_base):
                out["config"] = _cfg_to_stored(cur)
                out["config_pid"] = cur._pid or cfg_pid
                logger.info("[web] 配置变更随响应写回：%s" % (cur._pid or cfg_pid))
        except Exception:
            pass
        if import_errors:
            out["import_errors"] = import_errors
        # 1.7.105 日志桥：插件/垫片 print 输出随响应回传（Kotlin 落 App 日志）
        _logs = _drain_logs_json()
        if _logs:
            out["logs"] = _logs
        return json.dumps(out, ensure_ascii=False, default=str)
    except Exception as e:
        # 1.7.109：完整堆栈进日志桥（真机 handler 异常只给一行 str 无法定位）
        logger.error("[web] call_web_api %s %s 失败: %s" % (method, path, traceback.format_exc(limit=6)))
        _capture_log("call_web_api %s %s 异常:\n%s" % (method, path, traceback.format_exc(limit=6)))
        out = {
            "ok": "false",
            "error": "%s: %s" % (type(e).__name__, e),
            "import_errors": import_errors,
        }
        _logs = _drain_logs_json()
        if _logs:
            out["logs"] = _logs
        return json.dumps(out, ensure_ascii=False)


# ---------------------------------------------------------------- stub 模块
def _install_stub_modules():
    import types

    def mod(name, **attrs):
        m = types.ModuleType(name)
        m.__path__ = []   # 标记为包：允许被 from x.y import ... 作为父包
        for kk, vv in attrs.items():
            setattr(m, kk, vv)
        sys.modules[name] = m
        return m

    _Base = type("AstrBotMessageEvent", (object,), {})
    _EvtBase = type("AstrBotEvent", (object,), {})
    ast_mod = mod("astrbot", logger=logger, context=context)
    ast_mod.__version__ = "4.27.4"  # 1.7.301：插件用 __version__ 做能力判断，必须是版本字符串
    api_mod = mod("astrbot.api", logger=logger, AstrBot=type("AstrBot", (), {}),
                  FunctionTool=_FunctionTool,  # 1.7.297：工具基类，插件 class X(FunctionTool)
                  llm_tool=_llm_tool_deco)  # 1.7.301：from astrbot.api import llm_tool
    core_mod = mod("astrbot.core", register=_register, context=context, command=_command)
    action_mod = mod("astrbot.core.action", plain_result=plain_result, image_result=image_result, command=_command)
    plugin_mod = mod("astrbot.plugin", Plugin=Plugin, PluginConfig=PluginConfig)
    filt_mod = mod("astrbot.filter", command=_filter_command, filter=_FilterMod(),
                   on_astrbot_loaded=_hook_factory("on_astrbot_loaded"),
                   on_platform_loaded=_hook_factory("on_platform_loaded"))
    core_filter = mod("astrbot.core.filter", command=_filter_command, filter=_FilterMod(),
                      on_astrbot_loaded=_hook_factory("on_astrbot_loaded"),
                      on_platform_loaded=_hook_factory("on_platform_loaded"))
    core_base = mod("astrbot.core.base", AstrBotMessageEvent=_Base, AstrBotEvent=_EvtBase)
    mod("astrbot.core.platform.message_session",  # 1.7.297：安全分组 UMO 校验
        MessageSession=_MessageSession)
    api_evt = mod("astrbot.api.event", AstrBotMessageEvent=_Base, AstrBotEvent=_EvtBase,
                  AstrMessageEvent=_Base, AstrBotMessageEventResult=_Base, EventDispatcher=type("EventDispatcher", (object,), {}),
                  MessageChain=_MessageChain, MessageEventResult=_MessageEventResult)
    api_evt.__getattr__ = _module_getattr_factory("astrbot.api.event")
    api_evt_filter = mod(
        "astrbot.api.event.filter",
        command=_filter_command,
        filter=_FilterMod(),
        command_group=_command_group,
        regex=_regex,
        PermissionType=_PermissionType,  # 1.7.296：filter.PermissionType.ADMIN 等权限枚举
        PermissionTypeFilter=_any_stub_type("PermissionTypeFilter"),
        permission_type=_permission_type,
        event_message_type=_event_message_type,
        platform_adapter_type=_platform_adapter_type,
        custom_filter=_custom_filter,
        button_action=_button_action,
        on_plugin_loaded=_on_plugin_loaded,
        on_plugin_unloaded=_on_plugin_unloaded,  # 1.7.298
        on_astrbot_loaded=_hook_factory("on_astrbot_loaded"),  # 1.7.322
        on_platform_loaded=_hook_factory("on_platform_loaded"),  # 1.7.322
        on_llm_request=_hook_factory("on_llm_request"),
        on_llm_response=_hook_factory("on_llm_response"),
        on_decorating_result=_hook_factory("on_decorating_result"),
        on_waiting_llm_request=_hook_factory("on_waiting_llm_request"),
        on_agent_begin=_hook_factory("on_agent_begin"),
        on_agent_done=_hook_factory("on_agent_done"),
        on_using_llm_tool=_hook_factory("on_using_llm_tool"),
        on_llm_tool_respond=_hook_factory("on_llm_tool_respond"),
        after_message_sent=_hook_factory("after_message_sent"),
        on_plugin_error=_hook_factory("on_plugin_error"),
        llm_tool=_llm_tool_deco,  # 1.7.298
    )
    api_evt_filter.__getattr__ = _module_getattr_factory("astrbot.api.event.filter")
    ast_mod.api = api_mod
    ast_mod.core = core_mod
    ast_mod.filter = filt_mod
    ast_mod.plugin = plugin_mod
    api_mod.event = api_evt
    api_evt.filter = api_evt_filter
    core_mod.filter = core_filter
    core_mod.base = core_base
    core_mod.action = action_mod
    # --- Web API 桩（1.7.87：插件视图后端） ---
    web_mod = mod(
        "astrbot.api.web",
        request=request,
        json_response=_json_response,
        error_response=_error_response,
        file_response=_file_response,
        stream_response=_stream_response,
        PluginUploadFile=_UploadFile,
        PluginRequest=_CtxReq,
        PluginMultiDict=_MultiDict,
        PluginRequestProxy=_ReqProxy,
    )
    star_mod = mod(
        "astrbot.api.star",
        Context=type("Context", (object,), {}),
        Star=_StarBase,
        AstrBotPlugin=_StarBase,
        StarTools=_StarTools,  # 1.7.301：陪伴插件 from astrbot.api.star import StarTools
        AstrBotMessageEvent=_Base,
        AstrBotEvent=_EvtBase,
        AstrBotMessageEventResult=plain_result,
        Result=_Result,
        register=_register,
        command=_command,
        filter=_filter_command,
        logger=logger,
        context=context,
        EventDispatcher=type("EventDispatcher", (object,), {}),
        AstrBotConfig=_ABConfig,   # 1.7.109：dict 子类（官方语义；旧 PluginConfig 空类不可迭代）
    )
    api_mod.web = web_mod
    api_mod.star = star_mod
    ast_mod.star = star_mod
    core_mod.star = star_mod
    # quart 兼容（旧插件：from quart import jsonify, request）
    quart_mod = mod("quart", request=request, jsonify=_jsonify,
                    send_file=_file_response,  # 1.7.296：quart.send_file → 文件响应（插件导出接口用）
                    Response=type("Response", (object,), {}))
    # --- astrbot.api.all（4.x 插件首选聚合入口）：显式常用符号 + 未知符号万能兜底 ---
    api_all = mod(
        "astrbot.api.all",
        AstrBotConfig=_ABConfig,   # 1.7.109：dict 子类（官方语义；旧裸 dict 无 save_config）
        Image=_Image,
        Plain=_Plain, File=_File,  # 1.7.296：消息组件真实类型（旧版走万能 stub）
        FunctionTool=_FunctionTool,  # 1.7.297：工具基类
        logger=logger,
        AstrBotMessageEvent=_Base,
        AstrMessageEvent=_Base,
        AstrBotEvent=_EvtBase,
        Context=type("Context", (object,), {}),
        Star=_StarBase,
        AstrBotPlugin=_StarBase,
        AstrBotConfigType=dict,
        Plugin=Plugin,
        PluginConfig=PluginConfig,
        register=_register,
        command=_command,
        filter=_filter_command,
        command_group=_command_group,
        regex=_regex,
        permission_type=_permission_type,
        on_plugin_loaded=_on_plugin_loaded,
        on_plugin_unloaded=_on_plugin_unloaded,  # 1.7.298
        on_astrbot_loaded=_hook_factory("on_astrbot_loaded"),  # 1.7.322
        on_platform_loaded=_hook_factory("on_platform_loaded"),  # 1.7.322
        plain_result=plain_result,
        image_result=image_result,
        context=context,
    )
    api_all.__getattr__ = _module_getattr_factory("astrbot.api.all")
    api_mod.all = api_all
    # 消息组件（消息链）：Plain/At/Image/ActionRow/Button/File/Node/Nodes —— 按钮/转发/文件插件依赖真实类型
    msg_comp = mod(
        "astrbot.api.message_components",
        Plain=_Plain, At=_At, Image=_Image, ActionRow=_ActionRow, Button=_Button,
        File=_File, Node=_Node, Nodes=_Nodes,  # 1.7.296
        BaseMessageComponent=_BaseMessageComponent,  # 1.7.444：isinstance 过滤依赖
    )
    api_mod.message_components = msg_comp
    # --- astrbot.core.star.* 层级（GreedyStr / StarTools 等；未知符号兜底） ---
    core_star = mod("astrbot.core.star")
    core_star.__getattr__ = _module_getattr_factory("astrbot.core.star")
    core_star_filter = mod("astrbot.core.star.filter")
    core_star_filter.__getattr__ = _module_getattr_factory("astrbot.core.star.filter")
    core_star_filter_cmd = mod("astrbot.core.star.filter.command", GreedyStr=_GreedyStr)
    core_star_filter_cmd.__getattr__ = _module_getattr_factory("astrbot.core.star.filter.command")
    core_star_tools = mod("astrbot.core.star.star_tools", StarTools=_StarTools)
    core_star_tools.__getattr__ = _module_getattr_factory("astrbot.core.star.star_tools")
    # 旧式插件配置 API（1.7.298）：老插件 from astrbot.core.star.config import load_config 等
    core_star_config = mod(
        "astrbot.core.star.config",
        load_config=_legacy_load_config,
        put_config=_legacy_put_config,
        update_config=_legacy_update_config,
    )
    core_star_config.__getattr__ = _module_getattr_factory("astrbot.core.star.config")
    # 路径工具（1.7.301）：插件 import get_astrbot_data_path/get_astrbot_config_path 等
    # 必须拿到真实可写路径，否则 Path()/os.path.join() 直接 TypeError → 插件导入失败。
    core_utils = mod("astrbot.core.utils")
    core_utils.__getattr__ = _module_getattr_factory("astrbot.core.utils")
    astrbot_path_mod = mod(
        "astrbot.core.utils.astrbot_path",
        get_astrbot_path=get_astrbot_path,
        get_astrbot_root=get_astrbot_root,
        get_astrbot_data_path=get_astrbot_data_path,
        get_astrbot_config_path=get_astrbot_config_path,
        get_astrbot_plugin_path=get_astrbot_plugin_path,
        get_astrbot_builtin_plugin_path=get_astrbot_builtin_plugin_path,
        get_astrbot_plugin_data_path=get_astrbot_plugin_data_path,
        get_astrbot_t2i_templates_path=get_astrbot_t2i_templates_path,
        get_astrbot_webchat_path=get_astrbot_webchat_path,
        get_astrbot_temp_path=get_astrbot_temp_path,
        get_astrbot_skills_path=get_astrbot_skills_path,
        get_astrbot_workspaces_path=get_astrbot_workspaces_path,
        get_astrbot_system_tmp_path=get_astrbot_system_tmp_path,
        get_astrbot_site_packages_path=get_astrbot_site_packages_path,
        get_astrbot_knowledge_base_path=get_astrbot_knowledge_base_path,
        get_astrbot_backups_path=get_astrbot_backups_path,
    )
    astrbot_path_mod.__getattr__ = _module_getattr_factory("astrbot.core.utils.astrbot_path")
    core_utils.astrbot_path = astrbot_path_mod
    core_mod.utils = core_utils
    # 注册表（1.7.301）：插件导入时会遍历/追加 star_handlers_registry、star_registry、star_map
    core_star_handler = mod(
        "astrbot.core.star.star_handler",
        EventType=_EventType,
        star_handlers_registry=star_handlers_registry,
        StarHandlerRegistry=_StarHandlersRegistry,
        StarHandlerMetadata=_StarHandlerMetadata,
    )
    core_star_handler.__getattr__ = _module_getattr_factory("astrbot.core.star.star_handler")
    core_star_star = mod(
        "astrbot.core.star.star",
        star_map=star_map,
        star_registry=star_registry,
        StarMetadata=_StarMetadata,
    )
    core_star_star.__getattr__ = _module_getattr_factory("astrbot.core.star.star")
    core_star.star_handler = core_star_handler
    core_star.star = core_star_star
    core_log = mod("astrbot.core.log", LogManager=_LogManager)
    core_log.__getattr__ = _module_getattr_factory("astrbot.core.log")
    core_mod.log = core_log
    # ---- 第三方可选依赖桩（1.7.301）----
    # 陪伴插件导入期会直接 import aiocqhttp / sqlmodel；Lite 没有 OneBot 适配器和本地 SQLModel 数据库，
    # 这里给可导入的占位实现，保证插件主体与 WebUI 能加载（原生中心功能不可用属预期）。
    aiocqhttp_mod = mod("aiocqhttp")
    aiocqhttp_mod.__getattr__ = _module_getattr_factory("aiocqhttp")
    aiocqhttp_api = mod("aiocqhttp.api_impl", WebSocketReverseApi=_any_stub_type("WebSocketReverseApi"))
    aiocqhttp_api.__getattr__ = _module_getattr_factory("aiocqhttp.api_impl")
    aiocqhttp_mod.api_impl = aiocqhttp_api
    sqlmodel_mod = mod(
        "sqlmodel",
        select=lambda *a, **k: _any_stub_type("Select")(),
        Session=_any_stub_type("Session"),
        SQLModel=_any_stub_type("SQLModel"),
        Field=lambda *a, **k: _any_stub_type("Field")(),
        create_engine=lambda *a, **k: _any_stub_type("Engine")(),
    )
    sqlmodel_mod.__getattr__ = _module_getattr_factory("sqlmodel")
    # google-genai（Gemini 原生视频/生图）：Lite 无该 SDK，导入期给占位实现
    google_mod = mod("google")
    google_mod.__getattr__ = _module_getattr_factory("google")
    google_genai = mod("google.genai")
    google_genai.__getattr__ = _module_getattr_factory("google.genai")
    google_types = mod("google.genai.types")
    google_types.__getattr__ = _module_getattr_factory("google.genai.types")
    google_genai.types = google_types
    google_mod.genai = google_genai
    # jsonschema（工具参数校验）：异常类型必须是真的 Exception 子类，插件会 except ValidationError
    jsonschema_mod = mod("jsonschema")
    jsonschema_mod.__getattr__ = _module_getattr_factory("jsonschema")
    jsonschema_exc = mod(
        "jsonschema.exceptions",
        ValidationError=type("ValidationError", (Exception,), {}),
        SchemaError=type("SchemaError", (Exception,), {}),
    )
    jsonschema_exc.__getattr__ = _module_getattr_factory("jsonschema.exceptions")
    jsonschema_mod.exceptions = jsonschema_exc
    # mcp（Model Context Protocol SDK）：Lite 不跑 MCP，占位保证导入
    mcp_mod = mod("mcp")
    mcp_mod.__getattr__ = _module_getattr_factory("mcp")
    mcp_types = mod(
        "mcp.types",
        CallToolResult=_any_stub_type("CallToolResult"),
        ImageContent=_any_stub_type("ImageContent"),
        TextContent=_any_stub_type("TextContent"),
    )
    mcp_types.__getattr__ = _module_getattr_factory("mcp.types")
    mcp_mod.types = mcp_types
    # httpx：插件只用其异常类型做上传失败判定；Lite 未打包 httpx 时给 Exception 子类占位。
    # 若运行环境已有真实 httpx（如开发机），不覆盖。
    try:
        import importlib.util as _ilu
        _has_httpx = _ilu.find_spec("httpx") is not None
    except Exception:
        _has_httpx = False
    if not _has_httpx:
        _httpx_base = type("HTTPError", (Exception,), {})
        httpx_mod = mod(
            "httpx",
            HTTPError=_httpx_base,
            ConnectError=type("ConnectError", (_httpx_base,), {}),
            ConnectTimeout=type("ConnectTimeout", (_httpx_base,), {}),
            PoolTimeout=type("PoolTimeout", (_httpx_base,), {}),
            ReadTimeout=type("ReadTimeout", (_httpx_base,), {}),
            WriteTimeout=type("WriteTimeout", (_httpx_base,), {}),
            UnsupportedProtocol=type("UnsupportedProtocol", (_httpx_base,), {}),
        )
        httpx_mod.__getattr__ = _module_getattr_factory("httpx")

    # ---- 更多可选依赖桩（1.7.301）：只在真实包不存在时注册，避免覆盖开发机/未来内置版本 ----
    def _optional_stub(name, **attrs):
        try:
            import importlib.util as _ilu
            if _ilu.find_spec(name) is not None:
                return None
        except Exception:
            pass
        m = mod(name, **attrs)
        m.__getattr__ = _module_getattr_factory(name)
        return m

    # regex：Chaquopy 无 Android 轮子；用标准 re 代理（常用语法完全一致）
    if _optional_stub("regex") is not None:
        import re as _std_re
        _regex_mod = sys.modules["regex"]
        for _n in dir(_std_re):
            if not _n.startswith("__"):
                try:
                    setattr(_regex_mod, _n, getattr(_std_re, _n))
                except Exception:
                    pass
        _regex_mod.VERSION0 = 0
        _regex_mod.VERSION1 = 0
        _regex_mod.BESTMATCH = 0
        _regex_mod.DEFAULT_VERSION = 0

    # pydantic：AstrBot 4.x 依赖 v2（pydantic-core 无 Android 轮子）。给出最小可用模型子集。
    class _PydanticBaseModel:
        model_fields = {}

        def __init__(self, **data):
            for k, v in data.items():
                setattr(self, k, v)

        def model_dump(self, *a, **k):
            return dict(self.__dict__)

        def model_dump_json(self, *a, **k):
            return json.dumps(self.model_dump(), ensure_ascii=False, default=str)

        def dict(self, *a, **k):
            return self.model_dump()

        def json(self, *a, **k):
            return self.model_dump_json()

        def copy(self, *a, **k):
            try:
                return type(self)(**self.__dict__)
            except Exception:
                return self

        def model_copy(self, *a, **k):
            return self.copy()

    class _PydanticValidationError(Exception):
        pass

    def _pyd_field(default=None, **kwargs):
        if callable(default) and not isinstance(default, type):
            return default()  # default_factory
        return default

    def _pyd_validator(*a, **k):
        def deco(fn):
            return fn
        return deco

    class _PydTypeAdapter:
        def __init__(self, tp=None, *a, **k):
            self.tp = tp

        def validate(self, value, *a, **k):
            return value

        def dump_python(self, value, *a, **k):
            return value

        def dump_json(self, value, *a, **k):
            return json.dumps(value, ensure_ascii=False, default=str)

    if _optional_stub(
        "pydantic",
        BaseModel=_PydanticBaseModel,
        ValidationError=_PydanticValidationError,
        Field=_pyd_field,
        ConfigDict=dict,
        field_validator=_pyd_validator,
        model_validator=_pyd_validator,
        TypeAdapter=_PydTypeAdapter,
        PrivateAttr=lambda default=None, **k: default,
    ) is not None:
        import dataclasses as _dc
        _pyd_dc = mod("pydantic.dataclasses", dataclass=_dc.dataclass)
        _pyd_dc.__getattr__ = _module_getattr_factory("pydantic.dataclasses")
        sys.modules["pydantic"].dataclasses = _pyd_dc

    # psutil：只给监控/诊断用的占位指标
    class _PsutilVM:
        total = 0
        available = 0
        used = 0
        percent = 0.0

    class _PsutilProcess:
        def __init__(self, *a, **k):
            pass

        def __getattr__(self, n):
            if n.startswith("__"):
                raise AttributeError(n)
            return lambda *a, **k: None

    _optional_stub(
        "psutil",
        virtual_memory=lambda *a, **k: _PsutilVM(),
        cpu_percent=lambda *a, **k: 0.0,
        cpu_count=lambda *a, **k: 1,
        disk_usage=lambda *a, **k: type("DU", (), {"total": 0, "used": 0, "free": 0, "percent": 0.0})(),
        Process=_PsutilProcess,
        process_iter=lambda *a, **k: [],
        NoSuchProcess=type("NoSuchProcess", (Exception,), {}),
        AccessDenied=type("AccessDenied", (Exception,), {}),
    )

    # brotli：WebSocket 压缩；占位避免导入失败
    _optional_stub(
        "brotli",
        compress=lambda data, *a, **k: b"",
        decompress=lambda data, *a, **k: b"",
        error=type("error", (Exception,), {}),
    )
    # 1.7.314：aiohttp 只凭「brotli 模块可导入」就认定支持 br，默认在
    # Accept-Encoding 里带 br；Android 上没有真实 brotli C 扩展（只有上面的占位桩），
    # 服务端回 br 后解压必然失败 → aiohttp.ClientPayloadError（画境拾珍图片源/节假日
    # 接口实测）。这里把 aiohttp 的 br 协商关掉，回落到它原生支持的 gzip/deflate。
    try:
        import aiohttp.client_reqrep as _aio_req
        import aiohttp.compression_utils as _aio_cu
        import aiohttp.http_parser as _aio_hp
        _aio_cu.HAS_BROTLI = False
        _aio_hp.HAS_BROTLI = False
        _aio_req.HAS_BROTLI = False
        _aio_req.ClientRequest.DEFAULT_HEADERS[_aio_req.hdrs.ACCEPT_ENCODING] = "gzip, deflate"
    except Exception:
        pass

    # defusedxml：映射到标准库 ElementTree（Lite 本地数据场景够用）
    if _optional_stub("defusedxml") is not None:
        import xml.etree.ElementTree as _stdlib_et
        sys.modules["defusedxml"].ElementTree = _stdlib_et
        _dfx_et = mod("defusedxml.ElementTree")
        for _n in dir(_stdlib_et):
            if not _n.startswith("__"):
                try:
                    setattr(_dfx_et, _n, getattr(_stdlib_et, _n))
                except Exception:
                    pass
        sys.modules["defusedxml"].ElementTree = _dfx_et

    # cryptography：仅 QWeather JWT 签名使用；无 Android 轮子 → 占位签名实现
    if _optional_stub("cryptography") is not None:
        class _Ed25519PrivateKey:
            @classmethod
            def generate(cls):
                return cls()

            @classmethod
            def from_private_bytes(cls, data):
                return cls()

            def sign(self, data):
                return b""

            def public_key(self):
                return _any_stub_type("Ed25519PublicKey")()

        _cr = sys.modules["cryptography"]
        _hazmat = mod("cryptography.hazmat")
        _prim = mod("cryptography.hazmat.primitives")
        _asym = mod("cryptography.hazmat.primitives.asymmetric")
        _ed = mod("cryptography.hazmat.primitives.asymmetric.ed25519", Ed25519PrivateKey=_Ed25519PrivateKey)
        _ser = mod(
            "cryptography.hazmat.primitives.serialization",
            load_pem_private_key=lambda data, password=None, backend=None: _Ed25519PrivateKey(),
            Encoding=_any_stub_type("Encoding"),
            PrivateFormat=_any_stub_type("PrivateFormat"),
            PublicFormat=_any_stub_type("PublicFormat"),
            NoEncryption=_any_stub_type("NoEncryption"),
        )
        for _m in (_hazmat, _prim, _asym, _ed, _ser):
            _m.__getattr__ = _module_getattr_factory(_m.__name__)
        _prim.asymmetric = _asym
        _asym.ed25519 = _ed
        _hazmat.primitives = _prim
        _cr.hazmat = _hazmat

    # mijiaAPI：米家设备联动不可用，占位类/异常保证插件能加载
    if _optional_stub("mijiaAPI") is not None:
        _mj = sys.modules["mijiaAPI"]
        for _n in ("LoginError", "DeviceNotFoundError", "DeviceSetError",
                   "DeviceGetError", "DeviceActionError", "APIError"):
            setattr(_mj, _n, type(_n, (Exception,), {}))
        _mj.mijiaAPI = _any_stub_type("mijiaAPI")
        _mj.mijiaDevice = _any_stub_type("mijiaDevice")
        _mj.get_device_info = lambda *a, **k: {}
        _mj.__version__ = "0.0.0-lite"
        _mjd = mod("mijiaAPI.devices", DevAction=_any_stub_type("DevAction"), DevProp=_any_stub_type("DevProp"))
        _mjd.__getattr__ = _module_getattr_factory("mijiaAPI.devices")
        _mj.devices = _mjd
    # ===== 1.7.322 P2：Android 不可行包的降级门面 =====
    # 这些包没有 Android wheel（或体积不可接受），但 import 失败会让整个插件加载失败。
    # 这里给最小可用实现/清晰报错，让插件其余功能继续工作。

    # faiss：用 numpy 实现最常见的 IndexFlatIP/IndexFlatL2（语义检索插件降级可用）
    if _optional_stub("faiss") is not None:
        class _FaissIndex:
            def __init__(self, dim):
                self.d = int(dim)
                self._vecs = []
                self.ntotal = 0

            def add(self, vectors):
                try:
                    import numpy as _np
                    arr = _np.asarray(vectors, dtype="float32").reshape(-1, self.d)
                    self._vecs.extend([row.copy() for row in arr])
                except Exception:
                    for row in vectors:
                        self._vecs.append(list(row))
                self.ntotal = len(self._vecs)

            def train(self, *a, **k):
                return None

            def reset(self):
                self._vecs = []
                self.ntotal = 0

            def remove_ids(self, ids):
                try:
                    drop = set(int(x) for x in ids)
                    self._vecs = [v for i, v in enumerate(self._vecs) if i not in drop]
                    self.ntotal = len(self._vecs)
                except Exception:
                    pass

            def _search(self, queries, k, metric):
                import numpy as _np
                if not self._vecs:
                    q = _np.asarray(queries, dtype="float32").reshape(-1, self.d)
                    return _np.zeros((q.shape[0], k), "float32"), _np.full((q.shape[0], k), -1, "int64")
                mat = _np.asarray(self._vecs, dtype="float32")
                q = _np.asarray(queries, dtype="float32").reshape(-1, self.d)
                if metric == "ip":
                    scores = q @ mat.T
                else:
                    scores = -((q[:, None, :] - mat[None, :, :]) ** 2).sum(axis=2)
                idx = _np.argsort(-scores, axis=1)[:, :k]
                dist = _np.take_along_axis(scores, idx, axis=1)
                if idx.shape[1] < k:
                    pad = k - idx.shape[1]
                    idx = _np.pad(idx, ((0, 0), (0, pad)), constant_values=-1)
                    dist = _np.pad(dist, ((0, 0), (0, pad)), constant_values=-1)
                return dist.astype("float32"), idx.astype("int64")

            def search(self, queries, k):
                return self._search(queries, int(k), "ip")

        class _FaissL2(_FaissIndex):
            def search(self, queries, k):
                return self._search(queries, int(k), "l2")

        class IndexFlatIP(_FaissIndex):
            pass

        class IndexFlatL2(_FaissL2):
            pass

        class IndexIDMap:
            def __init__(self, index):
                self.index = index
                self.id_map = []

            @property
            def ntotal(self):
                return getattr(self.index, "ntotal", 0)

            def add_with_ids(self, vectors, ids):
                self.index.add(vectors)
                self.id_map.extend(int(x) for x in ids)

            def add(self, vectors):
                self.add_with_ids(vectors, range(len(vectors)))

            def search(self, queries, k):
                return self.index.search(queries, k)

            def remove_ids(self, ids):
                self.index.remove_ids(ids)

            def train(self, *a, **k):
                return None

        def _faiss_norm(x):
            # 官方 normalize_L2 是原地修改、返回 None
            try:
                import numpy as _np
                arr = _np.asarray(x, dtype="float32")
                norm = _np.linalg.norm(arr, axis=1, keepdims=True)
                arr /= _np.maximum(norm, 1e-12)
                try:
                    x[...] = arr
                except Exception:
                    pass
            except Exception:
                pass
            return None

        def _faiss_write(index, path):
            # 用 npz 而不是 pickle：门面类定义在函数内，pickle 无法按模块路径反序列化
            try:
                import numpy as _np
                ids = list(range(getattr(index, "ntotal", 0)))
                vecs = getattr(index, "_vecs", [])
                if isinstance(index, IndexIDMap):
                    ids = list(index.id_map)
                    vecs = getattr(index.index, "_vecs", [])
                _np.savez(
                    str(path), d=_np.asarray([getattr(index, "d", 0)]),
                    vecs=_np.asarray(vecs, dtype="float32"),
                    ids=_np.asarray(ids, dtype="int64"),
                )
            except Exception as e:
                raise RuntimeError("faiss 本地写索引失败: %s" % e)

        def _faiss_read(path):
            try:
                import numpy as _np
                z = _np.load(str(path))
                d = int(z["d"][0])
                vecs = z["vecs"]
                ids = [int(x) for x in z["ids"]]
                idx = IndexFlatIP(d)
                idx.add(vecs)
                if ids and any(i != j for j, i in enumerate(ids)):
                    m = IndexIDMap(idx)
                    m.id_map = ids
                    return m
                return idx
            except Exception as e:
                raise RuntimeError("faiss 本地读索引失败: %s" % e)

        _fm = sys.modules["faiss"]
        for _n, _v in (
            ("IndexFlatIP", IndexFlatIP), ("IndexFlatL2", IndexFlatL2),
            ("IndexFlat", IndexFlatIP), ("IndexIDMap", IndexIDMap),
            ("normalize_L2", _faiss_norm), ("write_index", _faiss_write),
            ("read_index", _faiss_read), ("__version__", "1.7.322-lite"),
        ):
            setattr(_fm, _n, _v)

    # curl_cffi：映射到 requests/httpx（忽略 impersonate/ja3 等浏览器指纹参数）
    if _optional_stub("curl_cffi") is not None:
        class CurlError(Exception):
            pass

        class _CurlResp:
            def __init__(self, r):
                self._r = r

            @property
            def status_code(self):
                return getattr(self._r, "status_code", 0)

            @property
            def ok(self):
                return 200 <= self.status_code < 400

            @property
            def url(self):
                return getattr(self._r, "url", "")

            @property
            def headers(self):
                return getattr(self._r, "headers", {})

            @property
            def cookies(self):
                return getattr(self._r, "cookies", {})

            @property
            def text(self):
                return getattr(self._r, "text", "")

            @property
            def content(self):
                return getattr(self._r, "content", b"")

            def json(self, *a, **k):
                return self._r.json(*a, **k)

            def raise_for_status(self):
                if hasattr(self._r, "raise_for_status"):
                    self._r.raise_for_status()

        def _clean_curl_kwargs(kwargs):
            for k in ("impersonate", "default_headers", "default_encoding", "ja3",
                      "interface", "allow_redirects", "verify", "http_version",
                      "curl_options", "debug", "quote", "content_callback"):
                kwargs.pop(k, None)
            return kwargs

        class Session:
            def __init__(self, *a, **k):
                import requests as _rq
                self._s = _rq.Session()
                for kk in ("headers", "cookies", "proxies", "verify"):
                    if kk in k and k[kk] is not None:
                        try:
                            setattr(self._s, kk, k[kk])
                        except Exception:
                            pass

            def request(self, method, url, **kwargs):
                try:
                    r = self._s.request(method, url, **_clean_curl_kwargs(dict(kwargs)))
                    return _CurlResp(r)
                except Exception as e:
                    raise CurlError(str(e))

            def get(self, url, **kwargs):
                return self.request("GET", url, **kwargs)

            def post(self, url, **kwargs):
                return self.request("POST", url, **kwargs)

            def close(self):
                self._s.close()

            def __enter__(self):
                return self

            def __exit__(self, *a):
                self.close()

        class AsyncSession:
            def __init__(self, *a, **k):
                import httpx as _hx
                self._c = _hx.AsyncClient(
                    headers=k.get("headers"), cookies=k.get("cookies"),
                    proxies=k.get("proxies"), verify=k.get("verify", True),
                    timeout=k.get("timeout"),
                )

            async def request(self, method, url, **kwargs):
                try:
                    kwargs = _clean_curl_kwargs(dict(kwargs))
                    r = await self._c.request(method, url, **kwargs)
                    return _CurlResp(r)
                except Exception as e:
                    raise CurlError(str(e))

            async def get(self, url, **kwargs):
                return await self.request("GET", url, **kwargs)

            async def post(self, url, **kwargs):
                return await self.request("POST", url, **kwargs)

            async def close(self):
                await self._c.aclose()

            async def __aenter__(self):
                return self

            async def __aexit__(self, *a):
                await self.close()

        def _curl_get(url, **kwargs):
            with Session() as s:
                return s.get(url, **kwargs)

        def _curl_post(url, **kwargs):
            with Session() as s:
                return s.post(url, **kwargs)

        _cc = sys.modules["curl_cffi"]
        _cc_req = mod(
            "curl_cffi.requests", Session=Session, AsyncSession=AsyncSession,
            get=_curl_get, post=_curl_post, request=lambda m, u, **k: Session().request(m, u, **k),
            Response=_CurlResp, CurlError=CurlError, RequestsError=CurlError,
            AsyncClient=AsyncSession, Client=Session,
        )
        _cc_req.__getattr__ = _module_getattr_factory("curl_cffi.requests")
        _cc.requests = _cc_req
        _cc.CurlError = CurlError
        _cc.__version__ = "0.0.0-lite"

    # msgspec：用标准库 json 提供 Struct/json（插件解析缓存/配置不崩）
    if _optional_stub("msgspec") is not None:
        class Struct:
            def __init__(self, **kwargs):
                for k, v in kwargs.items():
                    setattr(self, k, v)

            def to_dict(self):
                return {k: v for k, v in vars(self).items() if not k.startswith("_")}

            def __getattr__(self, n):
                if n.startswith("__"):
                    raise AttributeError(n)
                return None

        def _ms_field(default=None, **kwargs):
            return default

        class ValidationError(Exception):
            pass

        class DecodeError(Exception):
            pass

        class _MsJson:
            @staticmethod
            def encode(obj, *a, **k):
                return json.dumps(obj, ensure_ascii=False, default=str).encode("utf-8")

            @staticmethod
            def decode(data, *a, **k):
                try:
                    if isinstance(data, (bytes, bytearray)):
                        data = data.decode("utf-8", "replace")
                    return json.loads(data)
                except Exception as e:
                    raise DecodeError(str(e))

        class _MsMsgpack(_MsJson):
            pass

        def _defstruct(name, fields, **kwargs):
            return type(str(name), (Struct,), {"__annotations__": {str(f): object for f in (fields or [])}})

        _ms = sys.modules["msgspec"]
        for _n, _v in (
            ("Struct", Struct), ("field", _ms_field), ("json", _MsJson),
            ("msgpack", _MsMsgpack), ("ValidationError", ValidationError),
            ("DecodeError", DecodeError), ("defstruct", _defstruct),
            ("__version__", "0.0.0-lite"),
        ):
            setattr(_ms, _n, _v)

    # tiktoken：字符级近似 token 计数（插件用它估算上下文长度，不需要真实 BPE）
    if _optional_stub("tiktoken") is not None:
        class _TkEncoding:
            def __init__(self, name="cl100k_base"):
                self.name = name
                self._rev = {}

            def encode(self, text, *a, **k):
                s = str(text or "")
                ids = []
                for i in range(0, len(s), 4):
                    tok = 1000 + (hash(s[i:i + 4]) & 0x3FFFFF)
                    ids.append(tok)
                    self._rev.setdefault(tok, s[i:i + 4])
                return ids

            def decode(self, tokens, *a, **k):
                return "".join(self._rev.get(int(t), "") for t in (tokens or []))

            def encode_ordinary(self, text, *a, **k):
                return self.encode(text)

        _tk = sys.modules["tiktoken"]
        _tk.get_encoding = lambda name="cl100k_base", *a, **k: _TkEncoding(name)
        _tk.encoding_for_model = lambda model=None, *a, **k: _TkEncoding("cl100k_base")
        _tk.list_encoding_names = lambda: ["cl100k_base", "o200k_base"]
        _tk.Encoding = _TkEncoding
        _tk.__version__ = "0.0.0-lite"

    # playwright：Android 无法内置浏览器二进制；导入成功，launch 时给明确错误
    if _optional_stub("playwright") is not None:
        class _PwBrowserType:
            async def launch(self, *a, **k):
                raise RuntimeError("Android 本地版未内置 Playwright 浏览器，网页自动化功能不可用")

            async def launch_persistent_context(self, *a, **k):
                raise RuntimeError("Android 本地版未内置 Playwright 浏览器，网页自动化功能不可用")

            def launch_sync(self, *a, **k):
                raise RuntimeError("Android 本地版未内置 Playwright 浏览器，网页自动化功能不可用")

        class _Pw:
            def __init__(self):
                self.chromium = _PwBrowserType()
                self.firefox = _PwBrowserType()
                self.webkit = _PwBrowserType()

            async def stop(self):
                return None

            def start(self):
                return self

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

        class _PwCtx:
            def __init__(self, sync=False):
                self.sync = sync

            async def __aenter__(self):
                return _Pw()

            async def __aexit__(self, *a):
                return False

            def __enter__(self):
                return _Pw()

            def __exit__(self, *a):
                return False

        _pw = sys.modules["playwright"]
        _pw_async = mod("playwright.async_api", async_playwright=lambda: _PwCtx(False),
                        Page=_any_stub_type("Page"), Browser=_any_stub_type("Browser"),
                        BrowserContext=_any_stub_type("BrowserContext"), TimeoutError=TimeoutError)
        _pw_async.__getattr__ = _module_getattr_factory("playwright.async_api")
        _pw_sync = mod("playwright.sync_api", sync_playwright=lambda: _PwCtx(True),
                       Page=_any_stub_type("Page"), Browser=_any_stub_type("Browser"),
                       BrowserContext=_any_stub_type("BrowserContext"), TimeoutError=TimeoutError)
        _pw_sync.__getattr__ = _module_getattr_factory("playwright.sync_api")
        _pw.async_api = _pw_async
        _pw.sync_api = _pw_sync

    # fitz（PyMuPDF）：PDF 解析不可用，open 时明确报错
    if _optional_stub("fitz") is not None:
        def _fitz_open(*a, **k):
            raise RuntimeError("Android 本地版未内置 PyMuPDF，PDF 解析功能不可用")
        _fitz = sys.modules["fitz"]
        _fitz.open = _fitz_open
        _fitz.Document = _any_stub_type("fitz.Document")
        _fitz.__version__ = "0.0.0-lite"

    # chromadb / pymilvus：向量数据库不可用（faiss 已提供本地替代）
    if _optional_stub("chromadb") is not None:
        class _ChromaClient:
            def __init__(self, *a, **k):
                raise RuntimeError("Android 本地版未内置 Chroma，向量库不可用（可用 faiss 本地索引）")
        _chroma = sys.modules["chromadb"]
        _chroma.PersistentClient = _ChromaClient
        _chroma.Client = _ChromaClient
    if _optional_stub("pymilvus") is not None:
        _pm = sys.modules["pymilvus"]
        _pm.Collection = _any_stub_type("pymilvus.Collection")
        _pm.connections = _any_stub_type("pymilvus.connections")()
        _pm.__version__ = "0.0.0-lite"

    # 音频：sounddevice 无 PortAudio；提供空设备列表与 no-op，soundfile 真实可用
    if _optional_stub("sounddevice") is not None:
        _sd = sys.modules["sounddevice"]
        _sd.query_devices = lambda *a, **k: []
        _sd.query_hostapis = lambda *a, **k: []
        _sd.default = _any_stub_type("sounddevice.default")()
        _sd.play = lambda *a, **k: None
        _sd.stop = lambda *a, **k: None
        _sd.wait = lambda *a, **k: None
        _sd.rec = lambda *a, **k: []
        _sd.InputStream = _any_stub_type("sounddevice.InputStream")
        _sd.OutputStream = _any_stub_type("sounddevice.OutputStream")

    # soundfile：Chaquopy wheel 缺 libsndfile（import 即 OSError），给可导入的降级模块
    if _optional_stub("soundfile") is not None:
        def _sf_unsupported(*a, **k):
            raise RuntimeError("Android 本地版未内置 libsndfile，音频文件读写不可用")

        _sf = sys.modules["soundfile"]
        _sf.read = _sf_unsupported
        _sf.write = _sf_unsupported
        _sf.SoundFile = _any_stub_type("soundfile.SoundFile")
        _sf.available_formats = lambda *a, **k: {}
        _sf.available_subtypes = lambda *a, **k: {}
        _sf.__version__ = "0.0.0-lite"

    # imageio_ffmpeg：Android 无 ffmpeg 二进制
    if _optional_stub("imageio_ffmpeg") is not None:
        _iff = sys.modules["imageio_ffmpeg"]
        _iff.get_ffmpeg_exe = lambda *a, **k: ""
        _iff.get_ffmpeg_version = lambda *a, **k: ""
        _iff.read_frames = lambda *a, **k: (_ for _ in ()).throw(RuntimeError("Android 本地版未内置 ffmpeg"))

    # openai：轻量 SDK 门面（chat/embeddings/images/audio），把请求打到插件的 base_url
    if _optional_stub("openai") is not None:
        class _OAObj:
            def __init__(self, **kw):
                self.__dict__.update(kw)

            def __getitem__(self, key):
                return self.__dict__.get(key)

            def get(self, key, default=None):
                return self.__dict__.get(key, default)

            def __getattr__(self, n):
                if n.startswith("__"):
                    raise AttributeError(n)
                return None

        class _OAError(Exception):
            pass

        class _OAClientBase:
            def __init__(self, api_key=None, base_url=None, timeout=60, max_retries=2,
                         default_headers=None, **kwargs):
                self.api_key = api_key or kwargs.get("azure_api_key") or ""
                self.base_url = str(base_url or kwargs.get("azure_endpoint") or "https://api.openai.com/v1").rstrip("/")
                self.timeout = timeout
                self.default_headers = default_headers or {}
                self.chat = _OAObj(completions=self)
                self.embeddings = self
                self.images = self
                self.audio = _OAObj(speech=self)
                self.models = self

            def _url(self, path):
                if self.base_url.endswith(path):
                    return self.base_url
                return self.base_url + path

            def _post(self, path, payload):
                headers = {"Content-Type": "application/json"}
                headers.update(self.default_headers or {})
                if self.api_key:
                    headers["Authorization"] = "Bearer " + str(self.api_key)
                req = urllib.request.Request(
                    self._url(path), data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
                    headers=headers, method="POST",
                )
                last = None
                for _ in range(2):
                    try:
                        with urllib.request.urlopen(req, timeout=float(self.timeout or 60)) as resp:
                            return json.loads(resp.read().decode("utf-8", "replace"))
                    except urllib.error.HTTPError as e:
                        body = ""
                        try:
                            body = e.read().decode("utf-8", "replace")[:300]
                        except Exception:
                            pass
                        raise _OAError("OpenAI HTTP %s %s" % (e.code, body))
                    except Exception as e:
                        last = e
                raise _OAError(str(last or "OpenAI 请求失败"))

            def _chat_response(self, data):
                choices = []
                for i, ch in enumerate(data.get("choices") or []):
                    msg = ch.get("message") or {}
                    choices.append(_OAObj(
                        index=ch.get("index", i),
                        message=_OAObj(
                            content=msg.get("content"),
                            role=msg.get("role") or "assistant",
                            tool_calls=msg.get("tool_calls"),
                        ),
                        delta=_OAObj(content=msg.get("content"), role=msg.get("role") or "assistant"),
                        finish_reason=ch.get("finish_reason"),
                    ))
                usage = data.get("usage") or {}
                return _OAObj(
                    id=data.get("id") or "lite", model=data.get("model") or "",
                    choices=choices,
                    usage=_OAObj(
                        prompt_tokens=usage.get("prompt_tokens", 0),
                        completion_tokens=usage.get("completion_tokens", 0),
                        total_tokens=usage.get("total_tokens", 0),
                    ),
                )

            def _chat_payload(self, kwargs):
                payload = {}
                for k in ("model", "messages", "temperature", "top_p", "max_tokens",
                          "max_completion_tokens", "tools", "tool_choice", "response_format",
                          "presence_penalty", "frequency_penalty", "stop", "user", "n"):
                    if k in kwargs and kwargs[k] is not None:
                        payload[k] = kwargs[k]
                return payload

            def create(self, **kwargs):
                # chat.completions.create（同步）
                data = self._post("/chat/completions", self._chat_payload(kwargs))
                resp = self._chat_response(data)
                if kwargs.get("stream"):
                    return _OASyncStream(resp)
                return resp

            async def acreate(self, **kwargs):
                loop = asyncio.get_event_loop()
                return await loop.run_in_executor(None, lambda: self.create(**kwargs))

            def generate(self, **kwargs):
                # images.generate
                payload = {k: kwargs[k] for k in ("prompt", "model", "n", "size", "response_format", "quality", "style") if k in kwargs and kwargs[k] is not None}
                data = self._post("/images/generations", payload)
                items = [_OAObj(url=it.get("url"), b64_json=it.get("b64_json"), revised_prompt=it.get("revised_prompt"))
                         for it in (data.get("data") or []) if isinstance(it, dict)]
                return _OAObj(data=items, created=data.get("created"))

            async def agenerate(self, **kwargs):
                loop = asyncio.get_event_loop()
                return await loop.run_in_executor(None, lambda: self.generate(**kwargs))

            def embeddings_create(self, **kwargs):
                payload = {"input": kwargs.get("input"), "model": kwargs.get("model")}
                data = self._post("/embeddings", payload)
                items = [_OAObj(embedding=it.get("embedding"), index=it.get("index", i))
                         for i, it in enumerate(data.get("data") or []) if isinstance(it, dict)]
                return _OAObj(data=items, model=data.get("model"), usage=data.get("usage") or {})

            async def aembeddings_create(self, **kwargs):
                loop = asyncio.get_event_loop()
                return await loop.run_in_executor(None, lambda: self.embeddings_create(**kwargs))

            def list(self, *a, **k):
                return _OAObj(data=[])

            def close(self, *a, **k):
                return None

            async def aclose(self, *a, **k):
                return None

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            async def __aenter__(self):
                return self

            async def __aexit__(self, *a):
                return False

        class _OASyncStream:
            def __init__(self, resp):
                self._resp = resp

            def __iter__(self):
                ch = (self._resp.choices or [None])[0]
                text = getattr(getattr(ch, "message", None), "content", "") if ch else ""
                yield _OAObj(choices=[_OAObj(index=0, delta=_OAObj(content=text, role="assistant"), finish_reason=None)])
                yield _OAObj(choices=[_OAObj(index=0, delta=_OAObj(content=""), finish_reason="stop")])

        class _OAAsyncStream:
            def __init__(self, resp):
                self._resp = resp

            async def __aiter__(self):
                ch = (self._resp.choices or [None])[0]
                text = getattr(getattr(ch, "message", None), "content", "") if ch else ""
                yield _OAObj(choices=[_OAObj(index=0, delta=_OAObj(content=text, role="assistant"), finish_reason=None)])
                yield _OAObj(choices=[_OAObj(index=0, delta=_OAObj(content=""), finish_reason="stop")])

        class OpenAI(_OAClientBase):
            pass

        class AsyncOpenAI(_OAClientBase):
            def __init__(self, *a, **k):
                super().__init__(*a, **k)
                self.chat = _OAObj(completions=_OAAsyncCompletions(self))
                self.images = _OAAsyncImages(self)
                self.embeddings = _OAAsyncEmbeddings(self)

        class _OAAsyncCompletions:
            def __init__(self, client):
                self._c = client

            async def create(self, **kwargs):
                data = await self._c.acreate(**kwargs)
                if kwargs.get("stream"):
                    return _OAAsyncStream(data)
                return data

        class _OAAsyncImages:
            def __init__(self, client):
                self._c = client

            async def generate(self, **kwargs):
                return await self._c.agenerate(**kwargs)

        class _OAAsyncEmbeddings:
            def __init__(self, client):
                self._c = client

            async def create(self, **kwargs):
                return await self._c.aembeddings_create(**kwargs)

        # 同步客户端的 embeddings.create 指向 embeddings_create
        _OAClientBase.embeddings_create = _OAClientBase.embeddings_create

        def _patch_sync_embeddings(client):
            class _SyncEmbeddings:
                def __init__(self, c):
                    self._c = c

                def create(self, **kwargs):
                    return self._c.embeddings_create(**kwargs)
            return _SyncEmbeddings(client)

        _orig_init = _OAClientBase.__init__

        def _init(self, *a, **k):
            _orig_init(self, *a, **k)
            if not isinstance(self, AsyncOpenAI):
                self.embeddings = _patch_sync_embeddings(self)

        _OAClientBase.__init__ = _init

        _oa = sys.modules["openai"]
        for _n, _v in (
            ("OpenAI", OpenAI), ("AsyncOpenAI", AsyncOpenAI),
            ("AzureOpenAI", OpenAI), ("AsyncAzureOpenAI", AsyncOpenAI),
            ("OpenAIError", _OAError), ("APIError", _OAError),
            ("AuthenticationError", _OAError), ("RateLimitError", _OAError),
            ("APIConnectionError", _OAError), ("BadRequestError", _OAError),
            ("NOT_GIVEN", None), ("__version__", "0.0.0-lite"),
        ):
            setattr(_oa, _n, _v)
        _oa_types = mod("openai.types")
        _oa_chat = mod("openai.types.chat", ChatCompletion=_OAObj)
        _oa_chat.__getattr__ = _module_getattr_factory("openai.types.chat")
        _oa_types.chat = _oa_chat
        _oa_types.__getattr__ = _module_getattr_factory("openai.types")
        _oa.types = _oa_types

    # 其余不可行包：导入成功、使用时返回占位对象（比整个插件 import 失败好）
    for _stub_name in (
        "onnxruntime", "transformers", "torch", "sentence_transformers",
        "modelscope", "av", "pyautogui", "DrissionPage", "quickjs",
        "pysilk", "silk", "pymupdf", "sklearn", "scipy", "pandas",
        "matplotlib", "cv2", "opencv",
    ):
        _optional_stub(_stub_name)

    # 消息组件（core 路径，1.7.301）：插件常从 astrbot.core.message.components 导入
    core_message = mod("astrbot.core.message")
    core_message.__getattr__ = _module_getattr_factory("astrbot.core.message")
    core_msg_comp = mod(
        "astrbot.core.message.components",
        Plain=_Plain, At=_At, AtAll=_AtAll, Image=_Image,
        Record=_Record, Video=_Video, File=_File,
        Node=_Node, Nodes=_Nodes, Reply=_Reply, Forward=_Forward,
        Face=_Face, Json=_Json, Unknown=_Unknown,
        BaseMessageComponent=_BaseMessageComponent,
    )
    core_msg_comp.__getattr__ = _module_getattr_factory("astrbot.core.message.components")
    core_message.components = core_msg_comp
    core_mer = mod(
        "astrbot.core.message.message_event_result",
        MessageChain=_MessageChain,
        MessageEventResult=_MessageEventResult,
        EventResultType=_any_stub_type("EventResultType"),
        ResultContentType=_any_stub_type("ResultContentType"),
    )
    core_mer.__getattr__ = _module_getattr_factory("astrbot.core.message.message_event_result")
    core_message.message_event_result = core_mer
    core_mod.message = core_message
    core_star.filter = core_star_filter
    core_star_filter.command = core_star_filter_cmd
    core_star.star_tools = core_star_tools
    core_mod.star = core_star
    ast_mod.star = star_mod
    # 常用入口模块兜底：陌生子模块 import 不再直接失败（返回万能类）
    for _m in ("astrbot", "astrbot.api", "astrbot.core"):
        _mod = sys.modules.get(_m)
        if _mod is not None and not hasattr(_mod, "__getattr__"):
            try:
                _mod.__getattr__ = _module_getattr_factory(_m)
            except Exception:
                pass
    # 兜底范围扩大：所有 astrbot.* / quart / flask / fastapi stub 模块统一挂万能 __getattr__
    # （真实插件 from quart import send_file 等未显式提供的符号不再中断 import）
    for _n, _m in list(sys.modules.items()):
        if not isinstance(_m, types.ModuleType):
            continue
        if not (_n == "astrbot" or _n.startswith("astrbot.") or _n in ("quart", "flask", "fastapi", "pydantic")):
            continue
        if hasattr(_m, "__getattr__"):
            continue
        try:
            _m.__getattr__ = _module_getattr_factory(_n)
        except Exception:
            pass

# ---------------------------------------------------------------- 插件导入（含顶层目录回退）
def _find_entry(base, pid=None):
    """找入口（1.7.298）：根 main.py/plugin.py/<pid>.py → 单层子目录同名候选。

    官方容忍"与插件目录同名的 .py"作为入口（star_manager._get_classes），
    旧版只查 main/plugin 会把这类插件误报"未找到入口"。
    """
    names = ["main.py", "plugin.py"]
    if pid:
        for n in (str(pid).split(".")[-1] + ".py", str(pid) + ".py"):
            if n not in names:
                names.append(n)
    for name in names:
        p = os.path.join(base, name)
        if os.path.isfile(p):
            return p, base
    try:
        for child in sorted(os.listdir(base)):
            cdir = os.path.join(base, child)
            if not os.path.isdir(cdir) or child.startswith("."):
                continue
            for name in names:
                p = os.path.join(cdir, name)
                if os.path.isfile(p):
                    return p, cdir
    except Exception:
        pass
    return None, base

def _collect_module_commands(module, pid):
    """收集模块级/类级打过 _astr_cmd 标的函数（旧版漏掉模块级 → 命令永不触发）；
    1.7.88 追加：_astr_regex（filter.regex 正则触发）与 _astr_on_loaded（加载钩子）；
    且类方法优先绑定到已实例化对象（self 正确注入）。"""
    reg = _REGISTRY.setdefault(pid, {"main": module, "commands": {}, "aliases": {}, "import_error": ""})
    reg["main"] = module
    reg.setdefault("hooks", [])
    inst = reg.get("inst")

    def _bind(obj, name=None):
        if inst is not None and name and inspect.isfunction(obj):
            b = getattr(inst, name, None)
            if b is not None and getattr(b, "__func__", None) is obj:
                return b
        return obj

    def _collect(obj, name=None):
        if not callable(obj):
            return
        handler = _bind(obj, name)
        cmdname = _direct_attr(obj, "_astr_cmd")
        if cmdname:
            reg["commands"].setdefault(cmdname, handler)
        rx = _direct_attr(obj, "_astr_regex")
        if rx:
            reg["commands"].setdefault("regex::" + str(rx), handler)
        if _direct_attr(obj, "_astr_on_loaded"):
            if handler not in reg["hooks"]:
                reg["hooks"].append(handler)
        # 1.7.298：on_plugin_unloaded 单独收集，terminate_plugin 时触发
        if _direct_attr(obj, "_astr_on_unloaded"):
            reg.setdefault("unload_hooks", [])
            if handler not in reg["unload_hooks"]:
                reg["unload_hooks"].append(handler)
        # filter.event_message_type 消息监听：无命令命中时统一分发（上游 4.x 常见形态）
        if _direct_attr(obj, "_astr_event"):
            reg.setdefault("events", [])
            if handler not in reg["events"]:
                reg["events"].append(handler)
        # filter.button_action：按钮点击回调（key=按钮ID，"*"=匹配全部）
        ba_key = _direct_attr(obj, "_astr_button_action")
        if ba_key is not None:
            reg.setdefault("button_actions", {}).setdefault(str(ba_key), [])
            if handler not in reg["button_actions"][str(ba_key)]:
                reg["button_actions"][str(ba_key)].append(handler)
        hook_kind = _direct_attr(obj, "_astr_hook")
        if hook_kind:
            reg.setdefault("hook_kinds", {}).setdefault(str(hook_kind), [])
            if handler not in reg["hook_kinds"][str(hook_kind)]:
                reg["hook_kinds"][str(hook_kind)].append(handler)
        # 1.7.323：@filter.llm_tool 的类方法在装饰时登记的是未绑定函数（缺 self），
        # 实例化后这里替换成绑定方法，模型调用工具才能真正执行。
        if _direct_attr(obj, "_astr_llm_tool"):
            try:
                for _tn, _tw in list(_LLM_TOOLS.items()):
                    if getattr(_tw, "handler", None) is obj:
                        _LLM_TOOLS[_tn] = _LLMToolWrapper(
                            handler,
                            _tn,
                            getattr(_tw, "description", "") or getattr(obj, "__doc__", "") or "",
                            getattr(_tw, "parameters", None),
                        )
                        break
            except Exception:
                pass
        for alias in _as_str_list(_direct_attr(obj, "_astr_alias")):
            reg["aliases"][alias] = cmdname or ""

    for attr in list(vars(module).values()):
        _collect(attr)
        if isinstance(attr, type):
            for hname in dir(attr):
                if hname.startswith("__"):
                    continue
                try:
                    _collect(getattr(attr, hname), hname)
                except Exception:
                    continue


def _ensure_instance(pid, module):
    """兜底实例化：4.x 插件常不带 @register 装饰（框架自动扫 Star 子类），
    此前只有装饰路径会实例化 → inst=None → initialize/register_web_api 永不执行。"""
    reg = _REGISTRY.get(pid) or {}
    if reg.get("inst") is not None:
        return reg.get("inst")
    # 传 _CtxConfig（带 save_config）：插件 __init__ 常 self.config = config 原样覆盖（1.7.88）
    cfg = _CtxConfig(pid, _pending_config(pid))
    # 1.7.298：官方容忍"类名以 plugin 结尾或恰为 main"作为入口类，且不强制继承 Star。
    # 评分排序候选人：继承 Star 优先，其次名字符合官方习惯；排除明显辅助类。
    candidates = []
    for v in list(vars(module).values()):
        if not isinstance(v, type) or v in (_StarBase, _PluginCtx, _ABConfig, _CtxConfig):
            continue
        m = str(getattr(v, "__module__", ""))
        if not (m.startswith(pid) or m == "__main__"):
            continue
        name = str(getattr(v, "__name__", ""))
        lname = name.lower()
        # 排除明显不是入口的辅助类
        if lname.endswith(("error", "exception", "config", "result", "event", "request", "message")):
            continue
        score = 0
        if _StarBase in getattr(v, "__mro__", ()):
            score += 100
        if lname.endswith("plugin") or lname == "main":
            score += 50
        if score > 0:
            candidates.append((score, v))
    candidates.sort(key=lambda x: -x[0])
    for score, v in candidates:
        inst = None
        for args in ((context, cfg), (context,), (cfg,), (), (None, cfg), (None, None), (None,)):
            try:
                inst = v(*args)
                break
            except TypeError:
                continue
            except Exception:
                logger.error("插件 %s(%s) 实例化异常: %s" % (pid, v.__name__, traceback.format_exc(limit=2)))
                break
        if inst is not None:
            reg["inst"] = inst
            _force_lite_performance(inst)
            logger.info("[lifecycle] 插件 %s 兜底实例化：%s" % (pid, v.__name__))
            return inst
        logger.warning("插件 %s(%s) 兜底实例化失败（构造签名不兼容）" % (pid, v.__name__))
    return None

# 插件导入串行锁（1.7.95）：Web 首屏并发多请求（overview/checkin-groups/…同时到达）会
# 竞态 exec_module 同一插件——半初始化模块被并发使用导致注册表/实例状态错乱（交互时灵时不灵）。
_IMPORT_LOCK = threading.Lock()


def _import_plugin(pid, base):
    if pid in _LOADED:
        return
    with _IMPORT_LOCK:
        if pid in _LOADED:  # double-check：等锁期间可能已被其它线程完成
            return
        _import_plugin_inner(pid, base)


def _import_plugin_inner(pid, base):
    if pid in _LOADED:
        return
    main_py, root = _find_entry(base, pid)
    if main_py is None:
        reg = _REGISTRY.setdefault(pid, {"main": None, "commands": {}, "aliases": {}, "import_error": ""})
        reg["import_error"] = "未找到入口（已查 main.py/plugin.py/<插件名>.py，根目录与单层子目录）"
        return
    global _current_plugin_id
    _current_plugin_id = pid
    modname = pid
    if modname in sys.modules:
        module = sys.modules[modname]
    else:
        # 以"包"形式加载（submodule_search_locations）：main.py 兼作包 __init__，
        # 插件内的相对导入 from .checkin import ... 解析为 {pid}.checkin（1.7.88 修复多文件包 import）
        spec = importlib.util.spec_from_file_location(
            modname, main_py, submodule_search_locations=[root]
        )
        if spec is None or spec.loader is None:
            return
        module = importlib.util.module_from_spec(spec)
        sys.modules[modname] = module
        old_path = list(sys.path)
        if root not in sys.path:
            sys.path.insert(0, root)
        try:
            spec.loader.exec_module(module)
        except Exception:
            reg = _REGISTRY.setdefault(pid, {"main": module, "commands": {}, "aliases": {}, "import_error": ""})
            # 1.7.296：保存完整 traceback 的摘要（异常类名/消息 + 关键栈帧）；
            # 旧版 limit=3 + Kotlin take(300) 把真正的错误原因砍光，排障只能瞎猜。
            full_tb = traceback.format_exc()
            reg["import_error"] = _format_import_error(full_tb)
            reg["import_traceback"] = full_tb[:6000]  # 完整版留档（调试接口可读）
            _capture_log("[import] 插件 %s 导入失败: %s" % (pid, reg["import_error"]))
            return
        finally:
            sys.path[:] = old_path
    _REGISTRY.setdefault(pid, {"main": module, "commands": {}, "aliases": {}, "import_error": ""})
    _REGISTRY[pid]["main"] = module
    _REGISTRY[pid]["_root"] = root  # 1.7.297：供 _default_config_from_schema 读 _conf_schema.json
    # 1.7.298：官方 WebUI 视图目录探测——Lite 无 Dashboard iframe 容器，只支持 register_web_api JSON 桥。
    # 明确记日志代替静默白屏，用户能立刻知道"页面资源在但Lite渲染不了"。
    for _vdir in ("views", "pages"):
        _vp = os.path.join(root, _vdir)
        if os.path.isdir(_vp):
            try:
                _pages = [d for d in os.listdir(_vp) if os.path.isfile(os.path.join(_vp, d, "index.html"))]
            except Exception:
                _pages = []
            if _pages:
                _REGISTRY[pid]["views"] = _pages
                _capture_log("[webui] 插件 %s 含 %s/ 页面(%s)；Lite 仅支持 Web API，视图需 App 端适配"
                             % (pid, _vdir, ",".join(_pages[:5])))
    # 1.7.88：先兜底实例化（4.x 无 @register 装饰的插件），再收集（类方法绑定实例），再跑生命周期
    _ensure_instance(pid, module)
    _collect_module_commands(module, pid)
    # 生命周期（1.7.88 关键）：AstrBot 框架加载插件时会 await initialize()——
    # 插件的 plugin_web_api.register()（register_web_api）等关键副作用都在其中；
    # 不调用则 Web API 注册表恒空 → 页面按钮必 404。
    _run_lifecycle(pid)
    _LOADED.add(pid)


def _run_lifecycle(pid):
    """插件加载生命周期：initialize() + filter.on_plugin_loaded 钩子（失败仅记日志，不阻断分发）"""
    reg = _REGISTRY.get(pid) or {}
    reg.pop("_terminated", None)  # 1.7.298：重新加载时清除终止标记
    inst = reg.get("inst")
    init = getattr(inst, "initialize", None) if inst is not None else None
    if callable(init):
        try:
            _await_if_needed(init())
            logger.info("[lifecycle] 插件 %s initialize() 完成" % pid)
        except Exception:
            logger.error("[lifecycle] %s initialize() 失败: %s" % (pid, traceback.format_exc(limit=2)))
    for h in list(reg.get("hooks") or []):
        try:
            # 1.7.298：钩子签名兼容 0/1 参（官方 on_plugin_loaded 无参），旧版固定 h(None) 会 TypeError
            for call in _attempts_for(h, None, ""):
                try:
                    _await_if_needed(call())
                    break
                except TypeError:
                    continue
        except Exception:
            logger.warning("[lifecycle] %s on_plugin_loaded 钩子失败: %s" % (pid, traceback.format_exc(limit=1)))
    # 1.7.322：官方 on_astrbot_loaded / on_platform_loaded。旧版没有这两个装饰器，
    # 插件把"启动后注册定时任务/初始化资源"写在这里会永久不执行。
    hook_map = reg.get("hook_kinds") or {}
    for kind in ("on_astrbot_loaded", "on_platform_loaded"):
        for h in list(hook_map.get(kind) or []):
            try:
                for call in _attempts_for(h, None, ""):
                    try:
                        _await_if_needed(call())
                        break
                    except TypeError:
                        continue
                logger.info("[lifecycle] 插件 %s %s 钩子完成" % (pid, kind))
            except Exception:
                logger.warning("[lifecycle] %s %s 钩子失败: %s" % (pid, kind, traceback.format_exc(limit=1)))


_TERMINATED_KEEPALIVE = []  # 1.7.298：已显式 __del__ 的实例保活，防止 CPython GC 二次清理


def terminate_plugin(pid):
    """1.7.298：插件卸载生命周期，对齐官方 _terminate_plugin 语义。

    官方规则：类定义了 __del__ 则调用它，否则若有 terminate() 则 await 之 —— 二选一，__del__ 优先，
    避免两者都实现时重复清理。这里同步调 __del__、异步兼容 terminate()。
    """
    reg = _REGISTRY.get(pid) or {}
    inst = reg.get("inst")
    if inst is None or reg.get("_terminated"):
        return "false"
    try:
        reg["_terminated"] = True  # 幂等：同一实例不重复清理
        cls = type(inst)
        # 官方检查类 __dict__ 中是否显式定义 __del__（而非继承 object 的默认实现）
        if "__del__" in getattr(cls, "__dict__", {}):
            try:
                inst.__del__()
                # 保活实例：否则局部引用释放时 CPython 会自动再调一次 __del__ → 插件清理执行两遍。
                # 官方在卸载时真正释放对象，这里 Lite 长期驻留，延后到进程结束一并回收。
                _TERMINATED_KEEPALIVE.append(inst)
                logger.info("[lifecycle] 插件 %s __del__ 完成" % pid)
            except Exception:
                logger.warning("[lifecycle] %s __del__ 失败: %s" % (pid, traceback.format_exc(limit=1)))
        else:
            term = getattr(inst, "terminate", None)
            if callable(term):
                try:
                    _await_if_needed(term())
                    logger.info("[lifecycle] 插件 %s terminate() 完成" % pid)
                except Exception:
                    logger.warning("[lifecycle] %s terminate() 失败: %s" % (pid, traceback.format_exc(limit=1)))
        # 触发 on_plugin_unloaded 钩子（官方 OnPluginUnloadedEvent）
        for h in list(reg.get("unload_hooks") or []):
            try:
                for call in _attempts_for(h, None, ""):
                    try:
                        _await_if_needed(call())
                        break
                    except TypeError:
                        continue
            except Exception:
                logger.warning("[lifecycle] %s on_plugin_unloaded 钩子失败: %s" % (pid, traceback.format_exc(limit=1)))
        # 清实例/工具，防止重复 initialize 时残留资源
        reg["inst"] = None
        return "true"
    except Exception:
        logger.error("[lifecycle] %s terminate_plugin 异常: %s" % (pid, traceback.format_exc(limit=2)))
        return "false"


# ---------------------------------------------------------------- 调用与分发
# 持久事件循环（修“待久后超时”）：旧版每次 asyncio.run()/new_event_loop()+close()，
# 反复建毁 loop 会让插件里绑定 loop 的 Lock/Queue/ClientSession 失效（cannot reuse / different loop）。
_loop_ref = None


def _get_loop():
    """复用同一个事件循环；没有则创建一次并缓存。"""
    global _loop_ref
    try:
        return asyncio.get_running_loop()
    except RuntimeError:
        if _loop_ref is None or _loop_ref.is_closed():
            _loop_ref = asyncio.new_event_loop()
            asyncio.set_event_loop(_loop_ref)
        return _loop_ref


def ensure_loop_alive():
    """Kotlin 侧健康检查入口：验证/重建事件循环，返回 "true"/"false"。"""
    try:
        loop = _get_loop()
        if loop.is_closed():
            return "false"
        async def _ping():
            await asyncio.sleep(0.01)
            return True
        if loop.is_running():
            fut = asyncio.run_coroutine_threadsafe(_ping(), loop)
            return "true" if fut.result(timeout=2.0) else "false"
        return "true" if loop.run_until_complete(_ping()) else "false"
    except Exception:
        return "false"


_PLUGIN_CALL_TIMEOUT = 900  # 秒：单个插件协程的最长执行时间（超时取消，避免永久卡死调用线程）
# 1.7.438：120s 太短——下载类插件（如 JM-Cosmos 拉 61 张图 + 打包）实测 ~112s 就贴边，
# 稍大一点的本子会在收尾时被取消，表现为「下载完但什么都没发出来」。放宽到 15 分钟。


def _run_coro(coro):
    """在持久事件循环上执行协程（修“待久后超时”核心）。
    旧版用 asyncio.run()：每次新建并关闭 loop —— 插件里绑定 loop 的 asyncio.Lock /
    Queue / aiohttp.ClientSession 在第二次调用起就会报 "bound to a different event
    loop" / "cannot reuse"，表现为网页接口超时。现在统一复用 _get_loop()：
      · loop 未运行 → 本线程 run_until_complete；
      · loop 已被其它线程运行 → run_coroutine_threadsafe 投递并等待结果。
    1.7.256：两条路径都加超时（原来 fut.result() 无限等待，一个挂死的插件协程会永久卡住
    Kotlin 调用线程 → UI/消息线程无响应）。
    """
    loop = _get_loop()
    try:
        running = asyncio.get_running_loop()
    except RuntimeError:
        running = None
    if running is not None and running is loop:
        # 已在 loop 线程内：无法同步等待自身，交给调用方（实际不会走到：Kotlin 走 Java 线程）
        raise RuntimeError("shim loop 重入")
    if loop.is_running():
        fut = asyncio.run_coroutine_threadsafe(coro, loop)
        try:
            return fut.result(timeout=_PLUGIN_CALL_TIMEOUT)
        except concurrent.futures.TimeoutError:
            fut.cancel()
            msg = "插件协程超时（>%ss），已取消，避免卡死调用线程" % _PLUGIN_CALL_TIMEOUT
            logger.error(msg)
            raise TimeoutError(msg)
    return loop.run_until_complete(asyncio.wait_for(coro, _PLUGIN_CALL_TIMEOUT))


def _await_if_needed(r):
    # 异步生成器（async def ... yield，AstrBot 处理器常见形态）：消费全部产出
    if inspect.isasyncgen(r):
        async def _drain(g):
            out = []
            async for it in g:
                out.append(it)
            return out
        return _run_coro(_drain(r))
    # 同步生成器（def ... yield）
    if inspect.isgenerator(r):
        return list(r)
    if inspect.iscoroutine(r):
        return _run_coro(r)
    return r

def _attempts_for(handler, ev, arg):
    try:
        n = len([p for p in inspect.signature(handler).parameters if p not in ("self", "cls")])
    except Exception:
        try:
            n = max(handler.__code__.co_argcount - 1, 0)
        except Exception:
            n = 1
    if n <= 0:
        return [lambda: handler()]
    # 1.7.436：异步生成器函数的参数不匹配不会在“调用时”暴露（函数体尚未执行），
    # 旧的「换参数再试」会在函数体抛 TypeError 时用 event=None 重跑一遍，
    # 把真实错误掩盖成 'NoneType' object has no attribute 'get_sender_id'。
    # 对异步生成器只按签名给正确的一组参数，让体内异常原样上抛。
    if inspect.isasyncgenfunction(handler):
        if n == 1:
            return [lambda: handler(ev)]
        return [lambda: handler(ev, arg)]
    if n == 1:
        # 末位补 handler()：命令组头（filter.command_group 装饰的函数通常 0 参）被单独输入时
        # 不应报“处理器签名不兼容”
        return [lambda: handler(ev), lambda: handler(arg), lambda: handler()]
    if n == 2:
        return [lambda: handler(ev, arg), lambda: handler(None, ev), lambda: handler()]
    return [lambda: handler(None, ev, arg), lambda: handler(ev, arg), lambda: handler()]

def _media_part(kind, value):
    """媒体值 → 统一 part：URL / 本地路径 / base64 三选一。
    1.7.322：图片、语音、视频、文件共用；Kotlin 侧按字段选择发送通道。"""
    s = str(value or "").strip()
    if not s:
        return None
    if s.startswith("file://"):
        s = s[7:]
    p = {"type": str(kind)}
    if s.startswith(("http://", "https://")):
        p["url"] = s
    elif s.startswith("data:"):
        p["b64"] = s.split(",", 1)[-1]
    elif s.startswith("base64://"):
        p["b64"] = s[len("base64://"):]
    else:
        p["path"] = s
    return p


_EXPORT_DIRS = None


def _export_dirs():
    """插件产物对外的可读目录候选（按优先级）：App 外部 files/exports → files/downloads。"""
    global _EXPORT_DIRS
    if _EXPORT_DIRS is not None:
        return _EXPORT_DIRS
    out = []
    try:
        # _lite_files_root() = <App files>/astrbot_data → 上一层的上一层即 <外部根>
        files_dir = os.path.dirname(_lite_files_root())
        for name in ("exports", "downloads"):
            d = os.path.join(files_dir, name)
            try:
                os.makedirs(d, exist_ok=True)
                out.append(d)
            except Exception:
                pass
    except Exception:
        pass
    _EXPORT_DIRS = out
    return out


def _export_local_file(src, name=""):
    """把插件产物从 App 私有目录复制到外部可读目录，返回新路径；失败原样返回。

    1.7.449：JM-Cosmos 的 zip/pdf 落在 /data/data/<pkg>/files/...，Kotlin 侧
    java.io.File 读不到（不是权限问题，是路径不可见），导致文件永远发不出去。"""
    try:
        s = str(src or "")
        if not s or s.startswith(("http://", "https://")):
            return s
        if not os.path.isfile(s):
            return s
        base = os.path.basename(name or "") or os.path.basename(s)
        size = os.path.getsize(s)
        for d in _export_dirs():
            dst = os.path.join(d, base)
            try:
                if os.path.abspath(dst) == os.path.abspath(s):
                    return s
                import shutil
                shutil.copyfile(s, dst)
                logger.info("[导出] %s → %s（%dKB）" % (s, dst, size // 1024))
                return dst
            except Exception as e:
                logger.warning("[导出] 复制失败 %s: %s" % (d, e))
        return s
    except Exception:
        return src


def _component_parts(item, parts, rows):
    """把一个消息组件追加进 parts/rows（支持图片/语音/视频/文件/@/合并转发降级）。"""
    try:
        if item is None:
            return
        if isinstance(item, _ActionRow):
            r = _qq_button_rows(item)
            if r:
                rows.append(r)
            return
        if isinstance(item, _Plain):
            if item.text:
                parts.append({"type": "text", "text": str(item.text)})
            return
        if isinstance(item, _At):
            parts.append({"type": "text", "text": "@" + str(getattr(item, "qq", ""))})
            return
        if isinstance(item, _AtAll):
            parts.append({"type": "text", "text": "@全体成员"})
            return
        if isinstance(item, _Image):
            p = None
            if item.base64:
                p = {"type": "image", "b64": str(item.base64)}
            elif item.file:
                p = _media_part("image", item.file)
            elif item.url:
                p = _media_part("image", item.url)
            if p:
                parts.append(p)
            return
        if isinstance(item, _Record):
            p = _media_part("record", getattr(item, "file", "") or getattr(item, "url", "") or getattr(item, "path", ""))
            if p:
                parts.append(p)
            return
        if isinstance(item, _Video):
            p = _media_part("video", getattr(item, "file", "") or getattr(item, "url", "") or getattr(item, "path", ""))
            if p:
                parts.append(p)
            return
        if isinstance(item, _File):
            raw = str(getattr(item, "file", "") or getattr(item, "url", "") or "")
            # 1.7.439：有些插件按位置传 File(路径)，此时 name 才是路径
            if not raw:
                _n = str(getattr(item, "name", "") or "")
                if "/" in _n or "\\" in _n or _n.lower().endswith((".zip", ".pdf", ".txt", ".apk")):
                    raw = _n
            p = _media_part("file", raw)
            if p:
                p["name"] = str(getattr(item, "name", "") or "")
                # 1.7.449：本地文件在 App 内部私有目录（/data/data/<pkg>/...），
                # Kotlin 侧 java.io.File 看不到 → 旧版判定“源文件不存在”，产物永远不出现在 exports。
                # 这里直接把文件复制到外部可读目录（exports / downloads），交给 Kotlin 真实路径。
                if p.get("path"):
                    p["path"] = _export_local_file(p["path"], p.get("name") or "")
                parts.append(p)
            return
        if isinstance(item, _Nodes):
            lines = []
            for n in list(item):
                content = getattr(n, "content", None) or []
                if isinstance(content, str):
                    lines.append(content)
                else:
                    sub = []
                    for c in content:
                        if isinstance(c, _Plain):
                            sub.append(c.text)
                        elif isinstance(c, _Image) and (c.url or c.file):
                            sub.append("[图片] " + str(c.url or c.file))
                    lines.append("".join(sub))
            if lines:
                parts.append({"type": "text", "text": "\n".join(x for x in lines if x)})
            return
        # 未知组件：优先取真实属性（vars 避免 stub __getattr__ 造出假字段）
        d = getattr(item, "__dict__", None) or {}
        if d.get("text"):
            parts.append({"type": "text", "text": str(d["text"])})
            return
        for kind in ("image", "record", "video", "file"):
            if d.get(kind):
                p = _media_part(kind, d[kind])
                if p:
                    parts.append(p)
                return
        # 兜底：按字符串处理（保持旧行为）
        logger.info("[chain] 未识别组件 %s attrs=%s" % (
            type(item).__name__, list(d.keys())[:8]))
        s = str(item)
        if s and s not in ("None", "<object object>"):
            parts.append({"type": "text", "text": s})
    except Exception:
        return


def _merge_parts(parts):
    """相邻 text 合并、丢空、限制数量（避免插件误产出上百个空 part）。"""
    out = []
    for p in parts or []:
        if not isinstance(p, dict) or not p.get("type"):
            continue
        if p.get("type") == "text":
            t = str(p.get("text") or "")
            if not t:
                continue
            if out and out[-1].get("type") == "text":
                out[-1]["text"] = str(out[-1].get("text") or "") + t
            else:
                out.append({"type": "text", "text": t})
        else:
            if not (p.get("url") or p.get("path") or p.get("b64")):
                continue
            out.append(dict(p))
        if len(out) >= 20:
            break
    return out


def _chain_parts(chain):
    """MessageChain / 组件列表 / 字符串 → parts 列表（context.send_message 与 event.send 用）。"""
    parts, rows = [], []
    if chain is None:
        return []
    if isinstance(chain, str):
        return [{"type": "text", "text": chain}] if chain else []
    if isinstance(chain, _MessageChain) or isinstance(chain, (list, tuple)):
        for item in chain:
            _component_parts(item, parts, rows)
        return _merge_parts(parts)
    if isinstance(chain, _Result):
        return _merge_parts(_split_result(chain)[2])
    if isinstance(chain, dict):
        return _merge_parts(chain.get("parts") or [])
    return []


def _split_result(r):
    """分发结果 → (回复文本, 按钮行列表, 富媒体 parts)。支持 _Result / list / 字符串。
    1.7.322：图片/语音/视频不再拼成「🔗 url」文本，而是进入 parts 由 Kotlin 真实发送。
    1.7.440：_MessageChain 是 list 子类，旧版 `items = r if isinstance(r, list)` 会把
    消息链拆成一个个组件 → 每个组件落到 else 分支变成 str(<object at 0x..>) 被过滤，
    于是 event.send(MessageChain([Plain("进度 x/y")])) 的文本恒为空（进度全丢）。"""
    if isinstance(r, _MessageChain):
        items = [r]
    elif isinstance(r, (list, tuple)) and any(
        isinstance(x, (_Plain, _Image, _Record, _Video, _File, _At, _AtAll, _Nodes, _ActionRow))
        for x in r
    ):
        # 组件列表：整体当一条消息链处理（不能当多条结果）
        items = [r]
    elif isinstance(r, list):
        items = r
    else:
        items = [r]
    texts, rows, parts = [], [], []
    for it in items:
        if isinstance(it, _Result):
            if it.kind == "chain" and isinstance(it.payload, dict):
                p = it.payload
                if isinstance(p.get("parts"), list) and p.get("parts"):
                    parts.extend(p["parts"])
                else:
                    if p.get("text"):
                        parts.append({"type": "text", "text": str(p["text"])})
                    for u in (p.get("images") or []):
                        mp = _media_part("image", u)
                        if mp:
                            parts.append(mp)
                rows.extend(p.get("rows") or [])
            elif it.kind == "image":
                mp = _media_part("image", it.payload)
                if mp:
                    parts.append(mp)
            elif it.kind == "text":
                parts.append({"type": "text", "text": str(it.payload)})
            else:
                parts.append({"type": "text", "text": str(it.payload)})
        elif it is None:
            continue
        elif isinstance(it, _MessageChain) or (
            isinstance(it, (list, tuple)) and any(
                isinstance(x, (_Plain, _Image, _Record, _Video, _File, _At, _AtAll, _Nodes)) for x in it
            )
        ):
            parts.extend(_chain_parts(it))
        elif isinstance(it, (dict, list)):
            parts.append({"type": "text", "text": json.dumps(it, ensure_ascii=False)})
        else:
            _s = str(it)
            # 1.7.434：垫片内部对象偶尔漏进消息链，不要把 "<... object at 0x...>" 发给用户
            if _s.startswith("<") and " object at 0x" in _s:
                continue
            parts.append({"type": "text", "text": _s})
    parts = _merge_parts(parts)
    for p in parts:
        if p.get("type") == "text" and p.get("text"):
            texts.append(p["text"])
    return "\n".join(texts), rows[:5], parts


def _render_result(r):
    """分发结果 → 回复文本：支持 _Result / list[_Result]（async 生成器多产出）/ 字符串"""
    return _split_result(r)[0]


def _merge_sends(reply, ev):
    """1.7.298：把 event.send() 主动发送的内容并入本轮回复，避免静默丢失。"""
    pending = list(getattr(ev, "_pending_sends", None) or [])
    if not pending:
        return reply
    try:
        ev._pending_sends = []
    except Exception:
        pass
    combined = "\n".join(p for p in ([reply] if reply else []) + pending if p)
    return combined


def _take_pending_parts(ev):
    """1.7.429：取出 event.send() 兜底暂存的富媒体段落（文件/图片/语音/视频）。"""
    try:
        extra = list(getattr(ev, "_pending_parts", None) or [])
        ev._pending_parts = []
        if extra:
            logger.info("[pending] 取回 %d 个富媒体段落: %s" % (
                len(extra), [p.get("type") for p in extra]))
        return extra
    except Exception:
        return []


def dispatch(ids_json, text, session, configs_json="", event_json=""):
    """聊天命令派发入口：与 Web API 共用同一把可重入锁（1.7.256），
    避免「聊天命令」和「网页接口」同时改写插件实例/context.config 的竞态。
    1.7.314：event_json 携带发送者/群/消息 id（插件 get_sender_id/get_group_id 依赖）。"""
    with _WEB_CALL_LOCK:
        try:
            return _dispatch_locked(ids_json, text, session, configs_json, event_json)
        finally:
            # 1.7.439：避免后台任务把段落挂到已经结束的旧事件上
            _CURRENT_EV[0] = None


def _dispatch_locked(ids_json, text, session, configs_json="", event_json=""):
    ids = json.loads(ids_json or "[]")
    configs = {}
    if configs_json:
        try:
            configs = json.loads(configs_json)
        except Exception:
            configs = {}
    import_errors = {}
    ev_payload = {}
    if event_json:
        try:
            parsed = json.loads(event_json)
            if isinstance(parsed, dict):
                ev_payload = parsed
        except Exception:
            ev_payload = {}
    ev = _Event(text, session=session or "", payload=ev_payload)
    _CURRENT_EV[0] = ev
    for pid in ids:
        # 预置配置（实例化/刷新用）：coerce 真类型
        if configs_json:
            raw = (configs.get(pid) or {})
            _PENDING_CFG[pid] = {k: _coerce(v) for k, v in raw.items()}
        base = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), pid)
        _import_plugin(pid, base)
        _refresh_instance_config(pid, _pending_config(pid))
        reg = _REGISTRY.get(pid) or {}
        if reg.get("import_error"):
            import_errors[pid] = str(reg["import_error"])[:300]
        commands = reg.get("commands") or {}
        aliases = reg.get("aliases") or {}
        body = text.strip().lstrip("/")
        plain = body.split(" ")[0].lower()
        # 选出「最长匹配」而不是先到先得：命令组头 math 与子命令 math add 同时存在时，
        # 旧逻辑按字典顺序先命中 math → 以错误参数调用组头 → “处理器签名不兼容”。
        best = None  # (matched_len, handler, arg)
        for name, handler in commands.items():
            # regex 触发（filter.regex 打标，key 形如 regex::<pattern>）
            if str(name).startswith("regex::"):
                try:
                    if re.search(str(name)[7:], text) is None:
                        continue
                except re.error:
                    continue
                hit, arg, matched_len = True, text, len(text)
            else:
                n = str(name).lower()
                # aliases 是 {别名: 命令名}：反向收集该命令的所有别名，按实际命中的词截取参数
                alias_names = [str(k).lower() for k, v in aliases.items() if str(v).lower() == n]
                hit = False
                arg = ""
                matched_len = len(name)
                for tok in [n] + alias_names:
                    if not tok:
                        continue
                    if body.lower().startswith(tok):
                        rest = body[len(tok):]
                        if rest == "" or rest[0] in " :/":
                            hit = True
                            matched_len = len(tok)
                            break
                if hit:
                    arg = body[matched_len:].lstrip(" :/").strip()
            if hit and (best is None or matched_len > best[0]):
                best = (matched_len, handler, arg)
        if best is not None:
            handler, arg = best[1], best[2]
            # 注入该插件的真实配置（插件页保存的 key=value；值按形态反转 + "组.子" 展开嵌套）
            raw_cfg = configs.get(pid, {}) or {}
            context.config = _CtxConfig(
                pid, _expand_nested({k: _coerce(v) for k, v in raw_cfg.items()})
            )
            _refresh_instance_config(pid, _pending_config(pid))
            last_err = None
            last_tb = ""
            for call in _attempts_for(handler, ev, arg):
                try:
                    _raw = call()
                    # 1.7.434：异步生成器改为边跑边推进度（否则「开始下载」要等下载完才出现）
                    r = _run_coro(_drain_stream(_raw, ev)) if inspect.isasyncgen(_raw) else _await_if_needed(_raw)
                    reply, rows, parts = _split_result(r)
                    reply = _merge_sends(reply, ev)  # 1.7.298：并入 event.send() 主动消息
                    parts = _merge_parts(list(parts or []) + _take_pending_parts(ev))  # 1.7.429
                    _d = getattr(ev, "__dict__", None) or {}
                    if int(_d.get("_streamed_count", 0)) > 0:
                        # 中间文本已实时推送过，这里只保留富媒体，避免同一条消息出现两遍
                        reply = ""
                        parts = [p for p in (parts or []) if p.get("type") != "text"]
                    out = {"ok": "true", "reply": reply}
                    if rows:
                        out["buttons"] = rows
                    if parts:
                        out["parts"] = parts
                    logger.info("[dispatch] %s → 文本 %d 字，parts=%s" % (
                        pid, len(reply or ""), [p.get("type") for p in (parts or [])]))
                    # 1.7.439：命中命令的分支原来直接 return，_PLUGIN_LOGS 里的插件日志
                    # 被整批丢弃（App 日志里看不到 [Py] 行，排查全黑盒）。补齐。
                    _lg = _drain_logs_json()
                    if _lg:
                        out["logs"] = _lg
                    return json.dumps(out)
                except TypeError as e:
                    # 1.7.436：换参数重试前把 TypeError 落日志，避免真实错误被下一次尝试掩盖
                    logger.warning("[插件] %s 处理器 TypeError（将换参数重试）: %s" % (pid, e))
                    last_err = e
                    last_tb = traceback.format_exc()
                    continue
                except Exception as e:
                    # 1.7.436：完整堆栈进 stderr（logcat 可见），否则只剩一句错误信息无法定位
                    logger.error("[插件] %s 处理器异常: %s\n%s" % (pid, e, traceback.format_exc()))
                    last_err = e
                    last_tb = traceback.format_exc()
            if last_err is not None:
                _fire_plugin_error(pid, ev, last_err, getattr(handler, "__name__", ""), last_tb)
            return json.dumps({
                "ok": "false",
                "error": f"{last_err}" if last_err else "处理器签名不兼容",
                "import_errors": import_errors,
            })
        # 无命令命中 → 跑 @filter.event_message_type 消息监听（上游 4.x 常见形态）
        for handler in list(reg.get("events") or []):
            raw_cfg = configs.get(pid, {}) or {}
            context.config = _CtxConfig(
                pid, _expand_nested({k: _coerce(v) for k, v in raw_cfg.items()})
            )
            _refresh_instance_config(pid, _pending_config(pid))
            last_err = None
            last_tb = ""
            for call in _attempts_for(handler, ev, ""):
                try:
                    reply, rows, parts = _split_result(_await_if_needed(call()))
                    reply = _merge_sends(reply, ev)  # 1.7.298：并入 event.send() 主动消息
                    parts = _merge_parts(list(parts or []) + _take_pending_parts(ev))  # 1.7.429
                    if reply or rows or parts:
                        out = {"ok": "true", "reply": reply}
                        if rows:
                            out["buttons"] = rows
                        if parts:
                            out["parts"] = parts
                        return json.dumps(out)
                    break
                except TypeError as e:
                    # 1.7.436：换参数重试前把 TypeError 落日志，避免真实错误被下一次尝试掩盖
                    logger.warning("[插件] %s 处理器 TypeError（将换参数重试）: %s" % (pid, e))
                    last_err = e
                    last_tb = traceback.format_exc()
                    continue
                except Exception as e:
                    # 1.7.436：完整堆栈进 stderr（logcat 可见），否则只剩一句错误信息无法定位
                    logger.error("[插件] %s 处理器异常: %s\n%s" % (pid, e, traceback.format_exc()))
                    last_err = e
                    last_tb = traceback.format_exc()
            if last_err is not None:
                _fire_plugin_error(pid, ev, last_err, getattr(handler, "__name__", ""), last_tb)
                logger.debug("[event] %s 消息监听处理失败: %s" % (pid, last_err))
    # 无命中：若有导入失败，透出（Kotlin 侧记日志，不回给用户刷屏）
    out = {"ok": "false", "error": "", "import_errors": import_errors}
    _logs = _drain_logs_json()
    if _logs:
        out["logs"] = _logs
    return json.dumps(out)


class _ButtonInteraction:
    def __init__(self, payload):
        self.action_id = str(payload.get("action_id") or "")
        raw = payload.get("data")
        if isinstance(raw, str):
            try:
                raw = json.loads(raw)
            except Exception:
                pass
        self.data = raw if raw is not None else {}
        self.message_id = str(payload.get("message_id") or "")
        self.user_id = str(payload.get("user_id") or "")


class _ButtonEvent(_Event):
    """按钮点击事件：插件用 event.get_button_interaction() 读 action_id / data"""
    def __init__(self, payload):
        super().__init__("", session=str(payload.get("session") or ""))
        self._interaction = _ButtonInteraction(payload)
        self.sender = type("ButtonSender", (), {
            "id": self._interaction.user_id, "username": "", "nickname": ""
        })()

    def get_button_interaction(self, *a, **k):
        return self._interaction

    def get_sender_id(self, *a, **k):
        return self._interaction.user_id


def handle_button_interaction(ids_json, payload_json):
    """Kotlin 侧 INTERACTION_CREATE 入口：找到 @filter.button_action 处理器并执行。
    返回 {ok, reply, buttons, import_errors}，与 dispatch 同格式。"""
    try:
        ids = json.loads(ids_json or "[]")
        payload = json.loads(payload_json or "{}")
    except Exception:
        return json.dumps({"ok": "false", "error": "bad payload"})
    action_id = str(payload.get("action_id") or "")
    ev = _ButtonEvent(payload)
    import_errors = {}
    for pid in ids:
        base = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), pid)
        try:
            _import_plugin(pid, base)
        except Exception:
            continue
        reg = _REGISTRY.get(pid) or {}
        if reg.get("import_error"):
            import_errors[pid] = str(reg["import_error"])[:200]
        ba = reg.get("button_actions") or {}
        handlers = list(ba.get(action_id, [])) + list(ba.get("*", []))
        for h in handlers:
            last_err = None
            for call in _attempts_for(h, ev, ""):
                try:
                    reply, rows, parts = _split_result(_await_if_needed(call()))
                    out = {"ok": "true", "reply": reply}
                    if rows:
                        out["buttons"] = rows
                    if parts:
                        out["parts"] = parts
                    return json.dumps(out)
                except TypeError:
                    continue
                except Exception as e:
                    last_err = e
            if last_err is not None:
                logger.warning("[button] %s 回调失败: %s" % (pid, last_err))
    out = {"ok": "false", "error": "", "import_errors": import_errors}
    return json.dumps(out)

_install_stub_modules()
_install_meta_finder()


# ==== 1.7.427：强制 pycryptodome 走 ctypes 后端 ====
# Chaquopy 里 cffi 包可用，pycryptodome 3.21 会优先选 cffi 后端；它用同一个 FFI 实例
# 给多个 .so 声明同一批符号（SHA1_init 等），在 Android 上直接抛
# cffi.FFIError: multiple declarations of function SHA1_init，导致插件 import 失败。
# 这里在第一个 Crypto 导入之前临时把 cffi 藏起来，让 pycryptodome 退回 ctypes 后端
# （ctypes 不做全局符号声明，无冲突；已本地验证 AES/SHA256 结果正确）。
def _astrlite_force_ctypes_for_pycryptodome():
    try:
        import sys as _sys
        # 若 Crypto 已被别处用 cffi 后端初始化过，先卸载，保证按 ctypes 重新初始化
        for _m in [k for k in list(_sys.modules) if k == "Crypto" or k.startswith("Crypto.")]:
            _sys.modules.pop(_m, None)
        _absent = object()
        _saved = _sys.modules.get("cffi", _absent)
        _sys.modules["cffi"] = None
        try:
            import Crypto.Util._raw_api  # noqa: F401
        except Exception:
            pass
        finally:
            if _saved is _absent:
                _sys.modules.pop("cffi", None)
            else:
                _sys.modules["cffi"] = _saved
    except Exception:
        pass


_astrlite_force_ctypes_for_pycryptodome()

# ==== 1.7.428：给 Android 上的 Pillow 补 WebP 解码 ====
# Chaquopy 的 Pillow Android wheel 不含 _webp，禁漫等站点的 .webp 图片会让 PIL 报
# UnidentifiedImageError。shims/pil_webp_android.py 用 Android BitmapFactory 解码后转 PNG，
# 只拦截 WEBP 魔数，其它格式不受影响。
try:
    import pil_webp_android  # noqa: F401
except Exception:
    pass