package com.astrbot.lite.ui

/**
 * 插件页面 bridge 桩（1.7.92 HTTP 版）：
 * - `window.AstrBotPluginView/Page` 本地就绪（ready/context/t/onContext 官方契约）；
 * - apiGet/apiPost/upload 走**同源 fetch** `/{pid}/__api/{endpoint}` → 本地 HTTP 服务 →
 *   Python 插件注册的 Web API（不再依赖 addJavascriptInterface——真机反复失效的旧桥已弃用）；
 * - 返回值按官方规则解包（{status:"ok",data}→data、error→reject、普通 JSON 原样 resolve）；
 * - download/SSE 本地版明确拒绝（文案诚实）。
 * pid 取自页面自身 URL 首段（静态页 URL 形如 /{pid}/views/xxx/index.html）。
 * 全 ES5 写法（机顶盒老 WebView 兼容）。
 */
object PluginWebUiBridge {

    const val JS = """(function(){
  if (window.AstrBotPluginView) return;
  var ctx = {pluginName:"", displayName:"插件视图", pageName:"", pageTitle:"插件视图", locale:"zh-CN", i18n:{}, isDark:false, target:"plugin_page", version:"", themeColors:{}, health:{status:"ok"}};
  // 1.7.322：宿主在桥脚本前注入 window.__ASTRBOT_INITIAL_CTX（插件名/版本/i18n/主题），
  // 页面首屏 await bridge.ready() 就能拿到真实上下文，而不是空默认值。
  try { if (window.__ASTRBOT_INITIAL_CTX) { for (var _ck in window.__ASTRBOT_INITIAL_CTX) { if (Object.prototype.hasOwnProperty.call(window.__ASTRBOT_INITIAL_CTX, _ck)) ctx[_ck] = window.__ASTRBOT_INITIAL_CTX[_ck]; } } } catch (e) {}
  var PID = (location.pathname.split("/")[1] || "");
  function toB64(buf){
    var bytes = new Uint8Array(buf), bin = "", chunk = 0x8000;
    for (var i = 0; i < bytes.length; i += chunk) {
      bin += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
    }
    try { return btoa(bin); } catch (e) { throw new Error("文件编码失败"); }
  }
  function apiBase(){ return "/__api/" + encodeURIComponent(PID) + "/"; }
  function unwrap(res){
    if (!res || (res.ok !== true && res.ok !== "true")) {
      throw new Error((res && res.error) || "插件接口调用失败");
    }
    var p = res.payload;
    if (p && typeof p === "object") {
      if (p.status === "error") { throw new Error(p.message || "插件接口错误"); }
      // 1.7.322 官方规则：非错误响应只要 data 非 null 就解包，不要求 status=ok。
      // 旧版要求 status==="ok"，插件直接 return json_response({data:...}) 时页面拿到整包对象。
      if (Object.prototype.hasOwnProperty.call(p, "data") && p.data !== null) { return p.data; }
    }
    return p;
  }
  // ---- 通道A（主）：同源 fetch → 本地 HTTP 服务 ----
  function viaFetch(method, endpoint, params, bodyInit){
    var url = apiBase() + String(endpoint || "").replace(/^\/+/, "");
    if (params) {
      var qs = [];
      for (var k in params) {
        if (Object.prototype.hasOwnProperty.call(params, k)) {
          var v = params[k];
          if (v !== undefined && v !== null) qs.push(encodeURIComponent(k) + "=" + encodeURIComponent(v));
        }
      }
      if (qs.length) url += (url.indexOf("?") >= 0 ? "&" : "?") + qs.join("&");
    }
    var opt = { method: method, headers: { "Content-Type": "application/json" } };
    if (bodyInit !== undefined && bodyInit !== null) opt.body = bodyInit;
    return fetch(url, opt).then(function(resp){
      return resp.text().then(function(txt){
        var res = null;
        try { res = JSON.parse(txt); } catch (e) { res = null; }
        if (!res) { throw new Error("本地服务返回无法解析（HTTP " + resp.status + "）"); }
        return unwrap(res);
      });
    });
  }
  // ---- 通道B（备，参考 webprogress 回调制）：window.webview.post void 调用 + Native 回推 ----
  var seq = 0;
  var pending = {};
  window.__djcb = function(id, raw){
    var p = pending[id];
    if (!p) return;
    delete pending[id];
    try { p.resolve(unwrap(JSON.parse(raw))); } catch (e) { p.reject(e); }
  };
  function viaJsBridge(method, endpoint, params, bodyText){
    return new Promise(function(resolve, reject){
      if (!window.webview || typeof window.webview.post !== "function") {
        reject(new Error("JS桥未注入（window.webview 缺失）"));
        return;
      }
      var id = ++seq;
      pending[id] = { resolve: resolve, reject: reject };
      var payload = {
        callId: id, pid: PID, method: method,
        endpoint: String(endpoint || "").replace(/^\/+/, ""),
        query: params || {}, body: bodyText || ""
      };
      try { window.webview.post("api", JSON.stringify(payload)); }
      catch (e) { delete pending[id]; reject(e); return; }
      setTimeout(function(){
        if (pending[id]) { delete pending[id]; reject(new Error("JS桥超时（20 秒无回推）")); }
      }, 20000);
    });
  }
  // ---- 统一入口：A 失败自动降级 B（任一通道可用即可交互）----
  function request(method, endpoint, params, bodyInit){
    var bodyText = (bodyInit === undefined || bodyInit === null) ? null : bodyInit;
    return viaFetch(method, endpoint, params, bodyText)["catch"](function(errA){
      if (typeof console !== "undefined" && console.warn) {
        console.warn("[bridge] HTTP通道失败，降级JS桥:", errA && errA.message);
      }
      return viaJsBridge(method, endpoint, params, bodyText);
    });
  }
  // ---- 上下文监听 / i18n 点路径翻译（官方 bridge 语义）----
  var contextHandlers = [];
  function notifyCtx(){
    for (var i = 0; i < contextHandlers.length; i++) {
      try { contextHandlers[i](ctx); } catch (e) { try { console.error("context handler failed", e); } catch (_) {} }
    }
  }
  function ctxGetByPath(src, key){
    if (!src || typeof src !== "object" || !key) return undefined;
    var parts = String(key).split("."), cur = src;
    for (var i = 0; i < parts.length; i++) {
      if (!cur || typeof cur !== "object" || !(parts[i] in cur)) return undefined;
      cur = cur[parts[i]];
    }
    return cur;
  }
  function ctxTranslate(key, fallback){
    var locales = [ctx.locale, "zh-CN", "en-US"];
    for (var i = 0; i < locales.length; i++) {
      var loc = locales[i]; if (!loc) continue;
      var v = ctxGetByPath((ctx.i18n || {})[loc], key);
      if (v !== undefined && v !== null) return typeof v === "string" ? v : String(v);
    }
    return fallback || "";
  }
  function makeUrl(endpoint, params){
    var url = apiBase() + String(endpoint || "").replace(/^\/+/, "");
    if (params) {
      var qs = [];
      for (var k in params) {
        if (Object.prototype.hasOwnProperty.call(params, k)) {
          var v = params[k];
          if (v !== undefined && v !== null) qs.push(encodeURIComponent(k) + "=" + encodeURIComponent(v));
        }
      }
      if (qs.length) url += (url.indexOf("?") >= 0 ? "&" : "?") + qs.join("&");
    }
    return url;
  }
  function nativeCall(cmd, payload){
    return new Promise(function(resolve, reject){
      if (!window.webview || typeof window.webview.post !== "function") {
        reject(new Error("JS桥未注入（window.webview 缺失）"));
        return;
      }
      // callId 必须是数字：NativeBridge 用 optLong 解析，字符串 id 会被当成 -1（savefile 参数不全）
      var id = ++seq;
      pending[id] = { resolve: resolve, reject: reject };
      var obj = payload || {};
      obj.callId = id;
      try { window.webview.post(cmd, JSON.stringify(obj)); }
      catch (e) { delete pending[id]; reject(e); return; }
      setTimeout(function(){ if (pending[id]) { delete pending[id]; reject(new Error("本地桥超时（20 秒）")); } }, 20000);
    });
  }
  // ---- SSE（官方 subscribeSSE 语义：fetch 流式读取 + 取消）----
  var sseSeq = 0;
  var sseMap = {};
  function sseDispatch(id, handlers, raw, eventType, lastEventId){
    var parsed = raw;
    try { parsed = JSON.parse(raw); } catch (e) {}
    try {
      if (handlers && typeof handlers.onMessage === "function") {
        handlers.onMessage({ raw: raw, parsed: parsed, eventType: eventType || "message", lastEventId: lastEventId || "" });
      }
    } catch (e) {}
  }
  function sseHandleBlock(block, st, id, handlers){
    var lines = String(block || "").split(/\r?\n/);
    var data = [], ev = "", eid = st.lastId || "";
    for (var i = 0; i < lines.length; i++) {
      var line = lines[i];
      if (!line || line.charAt(0) === ":") continue;
      var p = line.indexOf(":");
      var field = p < 0 ? line : line.slice(0, p);
      var val = p < 0 ? "" : line.slice(p + 1);
      if (val.charAt(0) === " ") val = val.slice(1);
      if (field === "event") ev = val;
      else if (field === "data") data.push(val);
      else if (field === "id") eid = val;
    }
    if (eid) st.lastId = eid;
    if (data.length) sseDispatch(id, handlers, data.join("\n"), ev || "message", eid);
  }
  function subscribeSse(endpoint, handlers, params){
    handlers = handlers || {};
    var id = "sse_" + (++sseSeq);
    var ctrl = null;
    try { ctrl = (typeof AbortController !== "undefined") ? new AbortController() : null; } catch (e) { ctrl = null; }
    var closed = false, settled = false;
    sseMap[id] = { abort: function(){ closed = true; try { if (ctrl) ctrl.abort(); } catch (e) {} } };
    return new Promise(function(resolve, reject){
      fetch(makeUrl(endpoint, params), {
        method: "GET",
        headers: { "Accept": "text/event-stream", "Cache-Control": "no-cache" },
        signal: ctrl ? ctrl.signal : undefined
      }).then(function(resp){
        if (!resp.ok) throw new Error("SSE HTTP " + resp.status);
        settled = true;
        try { if (handlers.onOpen) handlers.onOpen(); } catch (e) {}
        resolve(id);
        if (!resp.body || typeof resp.body.getReader !== "function") {
          // 老内核无流式 body：降级 EventSource（同源 GET，无需鉴权头）
          try {
            var es = new EventSource(makeUrl(endpoint, params));
            sseMap[id] = { abort: function(){ closed = true; try { es.close(); } catch (e) {} } };
            es.onmessage = function(ev){ sseDispatch(id, handlers, ev.data, "message", ev.lastEventId); };
            es.onerror = function(){ if (!closed) { try { es.close(); } catch (e) {} delete sseMap[id]; if (handlers.onError) handlers.onError(); } };
          } catch (e) {
            if (handlers.onError) handlers.onError();
          }
          return;
        }
        var reader = resp.body.getReader();
        var dec = (typeof TextDecoder !== "undefined") ? new TextDecoder("utf-8") : null;
        var st = { buf: "", lastId: "" };
        function pump(){
          return reader.read().then(function(r){
            if (r.done) {
              if (!closed) {
                delete sseMap[id];
                try { if (handlers.onClose) handlers.onClose(); } catch (e) {}
              }
              return;
            }
            var txt = dec ? dec.decode(r.value, {stream: true}) : String.fromCharCode.apply(null, r.value);
            st.buf += txt;
            var idx;
            while ((idx = st.buf.indexOf("\n\n")) >= 0) {
              var block = st.buf.slice(0, idx);
              st.buf = st.buf.slice(idx + 2);
              sseHandleBlock(block, st, id, handlers);
            }
            return pump();
          });
        }
        return pump();
      }).catch(function(e){
        if (!settled) { delete sseMap[id]; try { reject(e); } catch (_) {} }
        else if (!closed) {
          delete sseMap[id];
          try { if (handlers.onError) handlers.onError(); } catch (_) {}
        }
      });
    });
  }
  var bridge = {
    ready: function(){ return Promise.resolve(ctx); },
    getContext: function(){ return ctx; },
    getLocale: function(){ return ctx.locale || "zh-CN"; },
    getI18n: function(){ return ctx.i18n || {}; },
    t: function(k, f){ return ctxTranslate(k, f); },
    onContext: function(handler){
      if (typeof handler !== "function") return function(){};
      contextHandlers.push(handler);
      try { handler(ctx); } catch (e) {}
      return function(){
        var i = contextHandlers.indexOf(handler);
        if (i >= 0) contextHandlers.splice(i, 1);
      };
    },
    __setInitialContext: function(c){
      if (c && typeof c === "object") {
        for (var k in c) { if (Object.prototype.hasOwnProperty.call(c, k)) ctx[k] = c[k]; }
        try { if (typeof ctx.isDark === "boolean") document.documentElement.setAttribute("data-theme", ctx.isDark ? "dark" : "light"); } catch (e) {}
        notifyCtx();
      }
    },
    apiGet: function(endpoint, params){ return request("GET", endpoint, params, null); },
    apiPost: function(endpoint, body){
      // FormData 直传（部分插件标准写法）→ 归一化为 __upload JSON（复用单文件+字段形态）
      if (typeof FormData !== "undefined" && body instanceof FormData) {
        var fields = {}, fileObj = null;
        body.forEach(function(v, k){
          if (v && typeof v === "object" && "name" in v && "size" in v) {
            if (!fileObj) fileObj = { file: v };
            else fields[k] = v.name;
          } else { fields[k] = v; }
        });
        if (fileObj) return uploadAs(fileObj.file, endpoint, fields);
        return request("POST", endpoint, null, JSON.stringify(fields));
      }
      return request("POST", endpoint, null, JSON.stringify(body === undefined ? {} : body));
    },
    upload: function(endpoint, file){
      return uploadAs(file, endpoint, {});
    },
    download: function(endpoint, params, filename){
      // 先取原始响应（不是 JSON 桥协议），再交给 Kotlin 保存到下载目录
      return fetch(makeUrl(endpoint, params)).then(function(resp){
        if (!resp.ok) throw new Error("下载失败 HTTP " + resp.status);
        var ct = (resp.headers.get("Content-Type") || "").toLowerCase();
        if (ct.indexOf("application/json") >= 0) {
          return resp.text().then(function(txt){
            var j = null;
            try { j = JSON.parse(txt); } catch (e) {}
            throw new Error((j && (j.message || j.error)) || "接口返回了错误，不是文件");
          });
        }
        return resp.arrayBuffer().then(function(buf){
          var name = filename || "download.bin";
          if (!filename) {
            var cd = resp.headers.get("Content-Disposition") || "";
            var m = /filename\\*?=(?:UTF-8''|")?([^";]+)/i.exec(cd);
            if (m && m[1]) { try { name = decodeURIComponent(m[1].replace(/"/g, "")); } catch (e) { name = m[1]; } }
          }
          return nativeCall("savefile", { filename: name, data_b64: toB64(buf) }).then(function(){
            return { filename: name };
          });
        });
      });
    },
    subscribeSSE: function(endpoint, handlers, params){ return subscribeSse(endpoint, handlers, params); },
    unsubscribeSSE: function(subscriptionId){
      var e = sseMap[subscriptionId];
      if (e && e.abort) { try { e.abort(); } catch (x) {} }
      delete sseMap[subscriptionId];
      return Promise.resolve({ subscriptionId: subscriptionId });
    },
    confirm: function(options){
      var o = (typeof options === "string") ? { message: options } : (options || {});
      var msg = (o.title ? String(o.title) + "\\n" : "") + String(o.message || o.text || "");
      try { return Promise.resolve(window.confirm(msg)); } catch (e) { return Promise.resolve(false); }
    },
    isAvailable: function(){ return true; },
    apiRequest: function(endpoint, opts){
      opts = opts || {};
      var m = String(opts.method || "GET").toUpperCase();
      if (m === "GET") return request("GET", endpoint, opts.params || opts.data || null, null);
      return request(m, endpoint, opts.params || null, JSON.stringify(opts.data === undefined ? {} : opts.data));
    },
    requestResize: function(){ return Promise.resolve(); },
    registerView: function(){ return function(){}; },
    registerDraftHandler: function(){ return function(){}; },
    health: { status: "ok" },
    view: {
      subscribe: function(){
        var err = new Error("No chat view snapshot is available.");
        err.code = "UNSUPPORTED_CAPABILITY";
        throw err;
      },
      action: function(){
        var err = new Error("View actions require a ChatUI view.");
        err.code = "UNSUPPORTED_CAPABILITY";
        return Promise.reject(err);
      }
    },
    chat: {
      fill: function(){ var e = new Error("Chat control is unavailable."); e.code = "UNSUPPORTED_CAPABILITY"; return Promise.reject(e); },
      send: function(){ var e = new Error("Chat control is unavailable."); e.code = "UNSUPPORTED_CAPABILITY"; return Promise.reject(e); }
    }
  };
  // 官方别名：get/post/delete/put（部分插件用 bridge.get(...)）
  bridge["delete"] = function(endpoint, params){ return request("DELETE", endpoint, params, null); };
  bridge["put"] = function(endpoint, body){ return request("PUT", endpoint, null, JSON.stringify(body === undefined ? {} : body)); };
  bridge.get = function(endpoint, params){ return bridge.apiGet(endpoint, params); };
  bridge.post = function(endpoint, body){ return bridge.apiPost(endpoint, body); };
  bridge.onContextChange = bridge.onContext;
  try {
    Object.defineProperty(bridge, "context", { get: function(){ return ctx; } });
  } catch (e) { bridge.context = ctx; }
  // 文件 → ArrayBuffer：File.arrayBuffer 是 Chrome 76+，设备 WebView 70 用 FileReader 兜底
  function fileToBuf(file){
    if (file && typeof file.arrayBuffer === "function") return file.arrayBuffer();
    return new Promise(function(resolve, reject){
      var fr = new FileReader();
      fr.onload = function(){ resolve(fr.result); };
      fr.onerror = function(){ reject(fr.error || new Error("读取文件失败")); };
      fr.readAsArrayBuffer(file);
    });
  }
  function uploadAs(file, endpoint, fields){
    if (!file) return Promise.reject(new Error("Missing uploaded file payload."));
    return fileToBuf(file).then(function(buf){
      var payload = {"__upload": {
        filename: file.name || "upload.bin",
        content_type: file.type || "application/octet-stream",
        data_b64: toB64(buf)
      }};
      if (fields && Object.keys(fields).length) payload.fields = fields;
      return request("POST", endpoint, null, JSON.stringify(payload));
    });
  }
  window.AstrBotPluginView = bridge;
  window.AstrBotPluginPage = bridge;
})();"""

    /**
     * 现代 JS 转译加载器（1.7.98 根因修复）：
     * 真机实证 `app.js:103` 的 `??`、34 处 `?.`、`replaceAll` 等 ES2020+ 语法在老 WebView
     * （Chromium<80）直接 SyntaxError → module 崩溃 → 按钮 handler 全没绑（"有动效无响应"）。
     * 方案：HTML 注入时把 `type="module"` 降级为 text/plain（浏览器不执行）→ 本加载器接管：
     * 拉依赖图 → Babel(env→chrome55) 统一降级转译 → 拓扑执行（babel 失败才回退原生 module）。
     * chrome55 目标：`?./??/replaceAll` 被转译、async/await 保持原生（避免 regenerator 依赖）。
     */
    const val MOD_LOADER_JS = """(function(){
  if (window.__modLoaderOn) return;
  window.__modLoaderOn = true;
  // ---- ES2017+ API polyfill（1.7.103 实证：WebView 70 无 Promise.allSettled → 首屏加载中断；
  // Babel preset-env 只转语法不补 API）----
  if (!Promise.allSettled) {
    Promise.allSettled = function(arr){
      return Promise.all(Array.prototype.map.call(arr, function(p){
        return Promise.resolve(p).then(
          function(v){ return {status:"fulfilled", value:v}; },
          function(e){ return {status:"rejected", reason:e}; }
        );
      }));
    };
  }
  if (!Object.fromEntries) {
    Object.fromEntries = function(iter){
      var o = {};
      Array.prototype.forEach.call(iter, function(kv){ o[kv[0]] = kv[1]; });
      return o;
    };
  }
  if (!String.prototype.matchAll) {
    String.prototype.matchAll = function(re){
      var g = new RegExp(re.source, (re.flags || "") + "g");
      var out = [], m;
      while ((m = g.exec(this)) !== null) out.push(m);
      return out;
    };
  }
  if (!String.prototype.replaceAll) {
    // 1.7.105 实证：WebView 70 无 replaceAll（Chrome 85+）——escapeHtml 一用就崩渲染
    String.prototype.replaceAll = function(search, replacement){
      return this.split(search).join(replacement);
    };
  }
  if (typeof globalThis === "undefined") { window.globalThis = window; }
  // ---- 转译结果缓存（1.7.111 卡顿根修：app.js 2MB Babel 需 18 秒 → 命中缓存毫秒级）----
  function cacheKey(u){ return "__tc__" + u; }
  function loadCached(u, srcLen){
    try {
      var raw = localStorage.getItem(cacheKey(u));
      if (!raw) return null;
      var o = JSON.parse(raw);
      if (o && o.s === srcLen && typeof o.c === "string" && o.c.length) return o.c;
    } catch(e) {}
    return null;
  }
  function saveCached(u, srcLen, code){
    try {
      localStorage.setItem(cacheKey(u), JSON.stringify({s: srcLen, c: code}));
    } catch(e) {
      // 配额溢出：清本键重试（单文件 >5MB 则放弃缓存，下次仍现场转译）
      try { localStorage.removeItem(cacheKey(u)); } catch(_) {}
      try { localStorage.setItem(cacheKey(u), JSON.stringify({s: srcLen, c: code})); } catch(_) {}
    }
  }
  function resolve(rel, base){ return new URL(rel, base).href; }
  function loadBabel(){
    if (window.Babel) {
      console.log("[mod-loader] Babel 已就绪 version=" + (Babel.version || "unknown"));
      return Promise.resolve();
    }
    return new Promise(function(res, rej){
      var s = document.createElement("script");
      // 1.7.101：URL 带版本参数——旧版 791KB Babel6 曾被 WebView 磁盘缓存（max-age 未过期直接命中），
      // 版本化 URL 让缓存键失效；配合服务端 no-store 双保险
      s.src = "/_runtime/babel.min.js?v=7264";
      s.onload = function(){
        if (window.Babel) { console.log("[mod-loader] Babel 已加载 version=" + (Babel.version || "unknown")); res(); }
        else rej(new Error("Babel 未就绪"));
      };
      s.onerror = function(){ rej(new Error("babel.min.js 加载失败")); };
      document.head.appendChild(s);
    });
  }
  function loadGraph(entry){
    var files = {};
    var queue = [entry];
    return new Promise(function(res, rej){
      function step(){
        if (!queue.length){ res(files); return; }
        var u = queue.shift();
        if (files[u]) { step(); return; }
        fetch(u).then(function(r){ if(!r.ok) throw new Error("HTTP " + r.status + " " + u); return r.text(); })
          .then(function(code){
            files[u] = code;
            var re = /(?:import|export)\s+(?:[\w*{},\s]+?\s+from\s+)?["'](\.[^"']+)["']|import\s*\(\s*["'](\.[^"']+)["']\s*\)/g;
            var m;
            while ((m = re.exec(code))) {
              var dep = m[1] || m[2];
              if (dep) {
                var abs = resolve(dep, u);
                if (!files[abs] && queue.indexOf(abs) < 0) queue.push(abs);
              }
            }
            step();
          })["catch"](rej);
      }
      step();
    });
  }
  function transpileExec(files, entry, t0){
    var mods = {};
    var order = [];
    var visited = {};
    function visit(u){
      if (visited[u]) return;
      visited[u] = true;
      var out;
      // 转译缓存命中（1.7.111）：跳过该文件的 Babel
      var hit = loadCached(u, files[u].length);
      if (hit) {
        out = hit;
        console.log("[mod-loader] 命中转译缓存 " + u.split("/").pop());
      } else {
        out = Babel.transform(files[u], {
          presets: [["env", { modules: "commonjs", targets: { chrome: "55" } }]],
          sourceType: "module", filename: u
        }).code;
        saveCached(u, files[u].length, out);
        console.log("[mod-loader] 转译 " + u.split("/").pop() + ": " + files[u].length + "→" + out.length + " 字节");
      }
      var deps = [];
      var re = /require\((['"])(\.[^'"]+)\1\)/g, m;
      while ((m = re.exec(out))) {
        var abs = resolve(m[2], u);
        if (files[abs]) deps.push(abs);
      }
      mods[u] = { code: out, deps: deps };
      deps.forEach(visit);
      order.push(u);
    }
    visit(entry);
    var cache = {};
    function requireOf(base){
      return function(rel){
        var abs = resolve(rel, base);
        var m = cache[abs];
        if (!m) throw new Error("依赖未预执行: " + rel);
        return m.exports;
      };
    }
    for (var i = 0; i < order.length; i++){
      var u = order[i];
      var mod = mods[u];
      var module = { exports: {} };
      cache[u] = module;
      (new Function("module", "exports", "require", mod.code))(module, module.exports, requireOf(u));
    }
    console.log("[mod-loader] 转译执行完成 " + order.length + " 模块，耗时 " + (Date.now() - (t0 || Date.now())) + "ms（ES新语法已降级）");
  }
  // 1.7.305：WebView 内核版本探测——Chromium 90+ 原生支持 ?. / ?? / replaceAll / globalThis。
  // 旧版无条件用 Babel 转译 397KB 图标库，导致页面首屏卡住数十秒（陪伴小屋一直转圈）。
  var CHROME_MAJOR = (function(){
    var m = (navigator.userAgent || "").match(/Chrome\/(\d+)/);
    return m ? parseInt(m[1], 10) : 0;
  })();
  function hasNewSyntax(code){
    // 老 WebView(70) 必崩的现代语法特征（宁多勿漏；漏检=回退原生也崩，不比现状差）
    return /\?\?|\?\.|\.replaceAll\s*\(|Promise\.allSettled|Object\.fromEntries|[^.\w]globalThis/.test(code);
  }
  function needsTranspile(code){
    // 现代内核直接原生执行，省掉 Babel（首屏速度关键）
    return CHROME_MAJOR < 90 && hasNewSyntax(code);
  }
  function runAsScript(code, entry){
    // blob script 执行（最接近原生 <script src> 语义：独立作用域、全局 var 可见）
    return new Promise(function(resolve, reject){
      var url;
      try { url = URL.createObjectURL(new Blob([code], {type: "application/javascript"})); }
      catch (e) { reject(e); return; }
      var s = document.createElement("script");
      s.src = url;
      s.onload = function(){ try { URL.revokeObjectURL(url); } catch(_){} resolve(); };
      s.onerror = function(){ reject(new Error("blob 脚本执行失败: " + entry)); };
      (document.head || document.documentElement).appendChild(s);
    });
  }
  function processOne(tag){
    if (!tag) return Promise.resolve();
    // 1.7.313：同一标签只执行一次。boot() 与 MutationObserver 会同时命中
    // 解析期插入的脚本（观察器先收到节点，DOMContentLoaded 后 boot 又扫一遍），
    // 旧版会让性能门控脚本执行两次 → 整个 77 脚本模板被激活两遍 →
    // app.js/room-editor.js 顶层 const 重复声明、3D 引擎初始化两套，
    // 直接把 WSA 的 32 位渲染进程撑崩（SIGTRAP）。
    if (tag.__modDone) return Promise.resolve();
    tag.__modDone = true;
    var entry = tag.src;
    if (!entry) return Promise.resolve();
    var t0 = Date.now();
    if (tag.hasAttribute("data-mod")) {
      // 1.7.305：现代内核直接用原生 ES module（浏览器自己解析依赖图），不再走 Babel
      if (CHROME_MAJOR >= 90) {
        return new Promise(function(res, rej){
          var s = document.createElement("script");
          s.type = "module";
          s.src = entry;
          s.onload = function(){ console.log("[mod-loader] module 原生执行 " + entry.split("/").pop()); res(); };
          s.onerror = function(){ rej(new Error("module 原生加载失败: " + entry)); };
          document.head.appendChild(s);
        });
      }
      // module：依赖图 + CJS 转译 + 拓扑执行（旧内核链路）
      return loadGraph(entry).then(function(files){
        var n = Object.keys(files).length, bytes = 0;
        Object.keys(files).forEach(function(u){ bytes += files[u].length; });
        console.log("[mod-loader] 依赖图就绪: " + n + " 文件 " + bytes + " 字节，准备转译…");
        return loadBabel().then(function(){ transpileExec(files, entry, t0); });
      });
    }
    // 1.7.311：现代内核的 classic 外部脚本直接原生 <script src> 执行。
    // 旧链路 fetch→text→Blob→blob script 会在 32 位渲染进程里产生 2~3 份代码副本，
    // WSA(x86) 加载完整 3D 页面时触发 V8 OOM（SIGTRAP）。原生加载由浏览器流式解析，内存最省。
    if (CHROME_MAJOR >= 90) {
      return new Promise(function(res, rej){
        var s = document.createElement("script");
        s.src = entry;
        s.async = false;
        s.onload = function(){ console.log("[mod-loader] classic 原生执行 " + entry.split("/").pop()); res(); };
        s.onerror = function(){ rej(new Error("classic 原生加载失败: " + entry)); };
        (document.head || document.documentElement).appendChild(s);
      });
    }
    // classic（1.7.108 新增）：单文件 fetch → 语法检测 → 按需转译 → blob 顺序执行
    return fetch(entry).then(function(r){
      if (!r.ok) throw new Error("HTTP " + r.status);
      return r.text();
    }).then(function(code){
      // 转译缓存命中（1.7.111）：源大小一致直接执行缓存产物，跳过 18 秒 Babel
      var hit = loadCached(entry, code.length);
      if (hit) {
        console.log("[mod-loader] 命中转译缓存 " + entry.split("/").pop() + "（源 " + code.length + "B）→ 直接执行");
        return runAsScript(hit, entry);
      }
      if (!needsTranspile(code)) {
        console.log("[mod-loader] classic 原样执行 " + entry.split("/").pop() + "（" + code.length + "B，Chrome " + CHROME_MAJOR + "）");
        return runAsScript(code, entry);
      }
      console.log("[mod-loader] classic 检出新语法，转译 " + entry.split("/").pop() + "（" + code.length + "B，Chrome " + CHROME_MAJOR + "）…");
      return loadBabel().then(function(){
        var out = Babel.transform(code, {
          presets: [["env", { modules: false, targets: { chrome: "55" } }]],
          sourceType: "script", filename: entry
        }).code;
        saveCached(entry, code.length, out);
        console.log("[mod-loader] 转译完成并已缓存 " + code.length + "→" + out.length + "B，耗时 " + (Date.now() - t0) + "ms");
        return runAsScript(out, entry);
      });
    });
  }
  function boot(){
    // 接管范围（1.7.108）：module(data-mod) + classic 外部脚本(data-lazy)。
    // companion 实证：app.js 是 classic 2.3MB 现代语法，旧版只接管 module → classic 直接
    // SyntaxError → 初始化中断 → 页面显示"加载失败：{error}"。
    var tags = document.querySelectorAll('script[type="text/plain"][data-mod], script[type="text/plain"][data-lazy]');
    if (!tags.length) { console.log("[mod-loader] 无需接管的脚本"); return; }
    console.log("[mod-loader] 接管 " + tags.length + " 个脚本（按 HTML 顺序串行执行）…");
    var seq = Promise.resolve();
    for (var i = 0; i < tags.length; i++){
      (function(tag){
        seq = seq.then(function(){ return processOne(tag); })["catch"](function(e){
          console.error("[mod-loader] 脚本失败 " + String(tag.src || "").split("/").pop() + ": " + e.message);
        });
      })(tags[i]);
    }
    seq.then(function(){ console.log("[mod-loader] 全部脚本处理完毕"); });
  }
  // 1.7.303：插件常把重脚本放进 <template>（性能门控通过后再 clone 到 DOM），
  // querySelectorAll 不会进入 template 内容 → 这些脚本永远不会执行（页面一直转圈）。
  // 这里监听动态插入的 text/plain 脚本，按插入顺序接管执行。
  function watchDynamicScripts(){
    var queue = Promise.resolve();
    function enqueue(tag){
      if (!tag || tag.__modQueued || tag.__modDone) return;
      tag.__modQueued = true;
      queue = queue.then(function(){ return processOne(tag); })["catch"](function(e){
        console.error("[mod-loader] 动态脚本失败 " + String(tag.src || "").split("/").pop() + ": " + e.message);
      });
    }
    function pick(node){
      if (!node || node.nodeType !== 1) return;
      if (node.matches && node.matches('script[type="text/plain"][data-mod], script[type="text/plain"][data-lazy]')) {
        enqueue(node);
      }
      if (node.querySelectorAll) {
        var inner = node.querySelectorAll('script[type="text/plain"][data-mod], script[type="text/plain"][data-lazy]');
        for (var i = 0; i < inner.length; i++) enqueue(inner[i]);
      }
    }
    try {
      new MutationObserver(function(muts){
        for (var i = 0; i < muts.length; i++) {
          var added = muts[i].addedNodes;
          for (var j = 0; j < added.length; j++) pick(added[j]);
        }
      }).observe(document.documentElement, { childList: true, subtree: true });
    } catch (e) {}
  }
  watchDynamicScripts();
  if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", boot);
  else boot();
})();"""

    /**
     * HTML 注入（每页统一，全部插件受益）：
     * ① 清除触摸焦点橙环（浏览器默认 :focus outline）；
     * ② **sticky hover 根治**（1.7.100 用户实证"点击后卡在鼠标停留样式"——触摸屏 Chrome 的
     *    :hover 滞留，插件 CSS 有 20+ 条 :hover 且无 @media (hover:none) 处理）：
     *    触摸结束后合成一次负坐标 mousemove，把 hover 从被点元素迁走；
     * ③ module 标签降级 ④ 转译 loader ⑤ bridge 桩（head 前置）。
     */
    fun inject(html: String, initialCtxJson: String? = null): String {
        // ① type=module → data-mod（依赖图转译链路）
        var processed = html.replace(
            Regex("""type\s*=\s*["']module["']""", RegexOption.IGNORE_CASE),
            """type="text/plain" data-mod="1"""",
        )
        // ② 无 type 且带 src 的 classic <script> → data-lazy（顺序接管：检测新语法按需转译）
        //    （companion 实证：app.js 是 classic、2.3MB 现代语法——只接管 module 会漏掉它）
        processed = processed.replace(
            Regex("""<script(?![^>]*\stype\s*=)[^>]*\ssrc\s*=\s*["'][^"']+["'][^>]*>""", RegexOption.IGNORE_CASE),
        ) { m ->
            m.value.replaceFirst("<script", """<script type="text/plain" data-lazy="1"""")
        }
        // ③ viewport / 窄屏样式：1.7.405 起由「插件转换」在 WebConverter.adaptHtml 中烘焙；
        //    这里只对没有适配标记的旧页面（转换前安装/外部 Web 根）做运行时兜底，
        //    不再每次加载都直接改写插件页面。
        val preAdapted = html.contains(com.astrbot.lite.core.WebConverter.ADAPT_MARKER)
        if (!preAdapted) {
            val narrow = try {
                val ctx = com.astrbot.lite.core.Storage.appContext
                ctx != null && ScreenUtil.isNarrow(ctx)
            } catch (_: Throwable) {
                false
            }
            val viewport = if (narrow) "width=device-width, initial-scale=1" else "width=1280, initial-scale=1"
            processed = processed.replace(
                Regex("""(<meta[^>]*name=["']viewport["'][^>]*content=["'])[^"']*""", RegexOption.IGNORE_CASE),
                "$1$viewport",
            )
            // 没有 viewport meta 的页面补一个，否则手机 WebView 默认按桌面 980px 渲染
            if (!Regex("""<meta[^>]*name=["']viewport["']""", RegexOption.IGNORE_CASE).containsMatchIn(processed)) {
                processed = Regex("""<head[^>]*>""", RegexOption.IGNORE_CASE).replaceFirst(
                    processed,
                    "<head><meta name=\"viewport\" content=\"$viewport\">",
                )
            }
        }
        val noModule = processed
        // 静态样式（去焦点环/窄屏防溢出）已随转换烘焙时不再重复注入；DPad 焦点样式始终由运行时提供
        val staticStyle = if (preAdapted) {
            ""
        } else {
            "*:focus{outline:none!important;-webkit-tap-highlight-color:transparent;}" +
                "button:focus,a:focus,[tabindex]:focus{outline:none!important;}" +
                // 手机窄屏：即使插件 CSS 写死了固定像素宽度，也强制图片/表格不撑破视口
                "@media (max-width:600px){html,body{max-width:100%!important;overflow-x:hidden!important;}" +
                "img,video{max-width:100%!important;height:auto!important;}" +
                "table{max-width:100%!important;display:block;overflow-x:auto!important;}}"
        }
        val style = "<style>" + staticStyle +
            // TV/DPad 焦点样式（1.7.111 焦点方案）：仅遥控器导航时由 JS 加 __dpad_focus 类——
            // 触摸设备永不出现（保持之前的触摸零残留），遥控器有醒目橙色焦点框
            ".__dpad_focus{outline:3px solid #FF9800 !important;outline-offset:1px;position:relative;z-index:9999;}</style>"
        val dpadNav = """<script>(function(){
  // DPad/遥控器网页导航（1.7.111 焦点方案）：首个遥控器按键后进入焦点模式——
  // 方向键在可交互元素间移动橙色焦点、确认键触发点击；触摸操作始终不显示焦点环。
  var mode = false, cur = null;
  function list(){
    var els = document.querySelectorAll('button, a[href], input, select, textarea, [tabindex]:not([tabindex="-1"])');
    return Array.prototype.filter.call(els, function(e){
      return !e.disabled && e.offsetParent !== null;
    });
  }
  function mark(el){
    if (cur) cur.classList.remove("__dpad_focus");
    cur = el;
    if (cur) {
      cur.classList.add("__dpad_focus");
      try { cur.focus({preventScroll:true}); } catch(e) { try{ cur.focus(); }catch(_){} }
      if (cur.scrollIntoView) { try { cur.scrollIntoView({block:"nearest"}); } catch(_){} }
    }
  }
  function move(dir){
    var items = list();
    if (!items.length) { return; }
    if (!cur || items.indexOf(cur) < 0) { mark(items[0]); return; }
    var r = cur.getBoundingClientRect();
    var best = null, bestD = Infinity;
    for (var i = 0; i < items.length; i++) {
      var e = items[i]; if (e === cur) continue;
      var b = e.getBoundingClientRect();
      var dx = (b.left + b.width/2) - (r.left + r.width/2);
      var dy = (b.top + b.height/2) - (r.top + r.height/2);
      var ok = (dir==="up" && dy < -4) || (dir==="down" && dy > 4) || (dir==="left" && dx < -4) || (dir==="right" && dx > 4);
      if (!ok) continue;
      var d = (dir==="up"||dir==="down") ? Math.abs(dy) + Math.abs(dx)*0.45 : Math.abs(dx) + Math.abs(dy)*0.45;
      if (d < bestD) { bestD = d; best = e; }
    }
    if (best) mark(best);
  }
  document.addEventListener("keydown", function(ev){
    var k = ev.keyCode;
    var dir = k===38?"up":k===40?"down":k===37?"left":k===39?"right":null;
    if (dir) { mode = true; ev.preventDefault(); move(dir); return; }
    // 确认键：DPAD_CENTER(23)/ENTER(13)/NUMPAD_ENTER(144)/SPACE(32)/BUTTON_A(96)
    if (!mode) return;
    if (k===23||k===13||k===144||k===32||k===96) {
      if (cur) { ev.preventDefault(); try { cur.click(); } catch(e) {} }
    }
  }, true);
})();</script>"""
        val touchFix = """<script>(function(){
  // 触摸设备 sticky :hover 根治：touchend 后把 hover 迁到 body，被点元素的"鼠标停留样式"立即失效
  if (!("ontouchstart" in window)) return;
  document.addEventListener("touchend", function(){
    setTimeout(function(){
      try {
        var el = document.body;
        el.dispatchEvent(new MouseEvent("mousemove", {bubbles: true, clientX: -8, clientY: -8}));
        el.dispatchEvent(new MouseEvent("mouseover", {bubbles: true, clientX: -8, clientY: -8}));
      } catch (e) {}
    }, 80);
  }, {passive: true});
})();</script>"""
        // Pre-inject JS-side console.log throttling (page-level, survives refresh): same message once per 2 seconds
        val consoleThrottleJS = """<script>(function(){
      if (window.__consoleThrottled) return;
      window.__consoleThrottled = true;
      var _log = console.log, _warn = console.warn, _err = console.error;
      var _map = {};
      function _throttle(fn, level){
        return function(){
          var msg = Array.prototype.slice.call(arguments).join(' ');
          var now = Date.now();
          var k = level + '|' + msg;
          if (!_map[k] || now - _map[k] >= 2000) { _map[k] = now; return fn.apply(console, arguments); }
        };
      }
      console.log = _throttle(_log, 'LOG');
      console.warn = _throttle(_warn, 'WARN');
      console.error = _throttle(_err, 'ERROR');
    })();</script>"""
        // 1.7.322：初始上下文必须在 bridge 脚本之前注入（页面首屏 await ready 就能拿到）
        val ctxScript = if (initialCtxJson.isNullOrBlank()) {
            ""
        } else {
            // 防止 i18n 文案里出现 </script> 提前闭合
            "<script>window.__ASTRBOT_INITIAL_CTX=" + initialCtxJson.replace("</", "<\\/") + ";</script>"
        }
        val tag = ctxScript + style + touchFix + dpadNav + consoleThrottleJS +
            "<script>" + MOD_LOADER_JS + "</script><script>" + JS + "</script>"
        val head = Regex("<head[^>]*>", RegexOption.IGNORE_CASE)
        return if (head.containsMatchIn(noModule)) {
            // quoteReplacement：脚本内的 $、\ 按字面处理（否则 $1/$0 引用会破坏脚本）
            head.replaceFirst(noModule, java.util.regex.Matcher.quoteReplacement(tag))
        } else {
            tag + noModule
        }
    }
}
