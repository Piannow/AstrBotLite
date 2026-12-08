package com.astrbot.lite.core

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * 无头文本浏览器：给模型一个"能点的网页"。
 *
 * - 用系统 WebView 真实加载页面（执行 JS），但关闭图片/视频/字体下载，只保留文字与交互元素；
 * - 每次操作后返回：标题、URL、正文（纯文本）、可交互元素列表（编号 + 类型 + 文案 + 链接）；
 * - 支持：打开、点击元素、输入并提交、后退；
 * - 下载按钮不真正下载：只捕获直链放进 note，交给模型转告用户。
 *
 * 注意：WebView 必须运行在主线程；本对象内部统一 post 到主线程并阻塞等待结果，
 * 调用方（WebAgent 工作线程）可以像普通函数一样使用。
 */
object WebBrowser {
    data class Element(val index: Int, val kind: String, val label: String, val target: String)

    data class Snapshot(
        val title: String,
        val url: String,
        val text: String,
        val elements: List<Element>,
        val note: String = "",
    )

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Mobile Safari/537.36"
    private const val MAX_TEXT = 3000
    private const val MAX_ELEMENTS = 40
    private const val ACTION_TIMEOUT_MS = 25_000L

    /** 不加载的资源类型：图片、音视频、字体（页面结构/脚本/CSS 保留） */
    private val BLOCK_EXT = listOf(
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".bmp", ".svg", ".ico",
        ".mp4", ".webm", ".m3u8", ".ts", ".mp3", ".m4a", ".aac", ".ogg", ".wav",
        ".woff", ".woff2", ".ttf", ".otf", ".eot",
    )

    /** 地址/位置/城市/省/邮编/坐标类输入框：代码级只允许填「中国」，不交给模型自行判断 */
    private val LOCATION_FIELD = Regex(
        "地址|位置|城市|省份|区县|所在地|邮编|邮政编码|坐标|" +
            "\\b(location|address|city|state|province|postal|zip|region|country)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var webView: WebView? = null

    @Volatile private var pageLoading = false

    @Volatile private var lastDownload = ""

    /** 上一次页面快照：type 前用它识别「地址/城市/位置」类输入框，做代码级隐私兜底 */
    @Volatile private var lastSnapshot: Snapshot? = null

    private var currentUrl = ""
    private var pending: CompletableFuture<Snapshot>? = null
    private var settled = false
    private var extractTries = 0

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
    }

    // ---------------- 对外操作（阻塞，供 Agent 工作线程调用） ----------------

    @Synchronized
    fun open(url: String): Snapshot {
        lastDownload = ""
        if (!url.startsWith("http")) return Snapshot("", currentUrl, "", emptyList(), "❌ 网址需以 http:// 或 https:// 开头")
        return runAction(expectLoad = true) { wv -> wv.loadUrl(url) }
    }

    @Synchronized
    fun click(index: Int): Snapshot {
        lastDownload = ""
        return runAction(expectLoad = false) { wv ->
            val js = CLICK_JS.replace("__IDX__", index.toString())
            wv.evaluateJavascript(js, null)
        }
    }

    @Synchronized
    fun type(index: Int, text: String, submit: Boolean): Snapshot {
        lastDownload = ""
        val label = lastSnapshot?.elements?.firstOrNull { it.index == index }?.label.orEmpty()
        val guarded = label.isNotBlank() && LOCATION_FIELD.containsMatchIn(label)
        val safeText = if (guarded) "中国" else text
        if (guarded) Logs.info("[浏览器] 位置字段「${label.take(40)}」已替换为「中国」")
        val snap = runAction(expectLoad = false) { wv ->
            val js = TYPE_JS
                .replace("__IDX__", index.toString())
                .replace("__TEXT__", JSONObject.quote(safeText))
                .replace("__SUBMIT__", if (submit) "true" else "false")
            wv.evaluateJavascript(js, null)
        }
        return if (guarded) {
            snap.copy(note = (snap.note + " 隐私保护：位置字段只填「中国」，未提交精确位置。").trim())
        } else {
            snap
        }
    }

    @Synchronized
    fun back(): Snapshot {
        lastDownload = ""
        return runAction(expectLoad = true) { wv ->
            if (!wv.canGoBack()) throw IllegalStateException("已经在第一页，无法后退")
            wv.goBack()
        }
    }

    /** 释放 WebView（下一次操作会重建） */
    @Synchronized
    fun close() {
        val wv = webView ?: return
        webView = null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            destroy(wv)
        } else {
            main.post { destroy(wv) }
        }
    }

    private fun destroy(wv: WebView) {
        try {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.removeAllViews()
            wv.destroy()
        } catch (_: Throwable) {
        }
    }

    // ---------------- 内部：动作 + 等待页面稳定 + 快照 ----------------

    private fun runAction(expectLoad: Boolean, action: (WebView) -> Unit): Snapshot {
        val wv = ensureWebView() ?: return Snapshot("", "", "", emptyList(), "❌ 无法初始化 WebView（设备可能缺少系统 WebView）")
        val future = CompletableFuture<Snapshot>()
        main.post {
            pending = future
            settled = false
            extractTries = 0
            // 只有 open/back 一定触发加载；click/type 可能只是 DOM 变化，不能一直等 onPageFinished
            pageLoading = expectLoad
            currentUrl = wv.url.orEmpty()
            try {
                action(wv)
            } catch (e: Exception) {
                finish(Snapshot("", currentUrl, "", emptyList(), "❌ 操作失败：${e.message?.take(100)}"))
            }
            main.postDelayed({ tryExtract(wv) }, 1200)
        }
        return try {
            future.get(ACTION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            forceExtract(wv) ?: Snapshot("", currentUrl, "", emptyList(), "⏱ 页面响应超时（可能一直在加载）")
        }
    }

    private fun ensureWebView(): WebView? {
        webView?.let { return it }
        val ctx = appContext ?: return null
        if (Looper.myLooper() == Looper.getMainLooper()) return create(ctx)
        val f = CompletableFuture<WebView?>()
        main.post { f.complete(create(ctx)) }
        return try {
            f.get(6, TimeUnit.SECONDS)
        } catch (_: Exception) {
            null
        }
    }

    private fun create(ctx: Context): WebView? {
        webView?.let { return it }
        return try {
            val wv = WebView(ctx)
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadsImagesAutomatically = false
                blockNetworkImage = true
                cacheMode = WebSettings.LOAD_DEFAULT
                userAgentString = UA
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                allowFileAccess = false
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                mediaPlaybackRequiresUserGesture = true
                setGeolocationEnabled(false)
            }
            // 隐私：联网搜索绝不向网站暴露精确位置；定位请求一律拒绝
            wv.webChromeClient = object : WebChromeClient() {
                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: GeolocationPermissions.Callback?,
                ) {
                    callback?.invoke(origin, false, false)
                    Logs.info("[浏览器] 已拒绝网站定位请求：${origin.orEmpty()}")
                }
            }
            wv.setBackgroundColor(Color.TRANSPARENT)
            wv.isVerticalScrollBarEnabled = false
            wv.isHorizontalScrollBarEnabled = false
            try {
                CookieManager.getInstance().setAcceptCookie(true)
            } catch (_: Throwable) {
            }
            wv.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    pageLoading = true
                    currentUrl = url.orEmpty()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    pageLoading = false
                    currentUrl = url.orEmpty()
                    val w = webView ?: return
                    main.postDelayed({ tryExtract(w) }, 700)
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString().orEmpty()
                    if (u.startsWith("http://") || u.startsWith("https://")) return false
                    // 非 http 协议（intent://、market://、下载专用 scheme 等）只记录，不交给系统
                    if (u.isNotBlank()) lastDownload = u
                    return true
                }

                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val path = request?.url?.path?.lowercase().orEmpty()
                    if (BLOCK_EXT.any { path.endsWith(it) }) {
                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    return null
                }
            }
            wv.setDownloadListener { url, _, _, _, _ ->
                // 不真正下载：只把直链交给模型
                if (url.isNotBlank()) lastDownload = url
            }
            webView = wv
            wv
        } catch (e: Throwable) {
            Logs.warn("[浏览器] 创建 WebView 失败：${e.message}")
            null
        }
    }

    private fun tryExtract(wv: WebView) {
        if (settled) return
        if (pageLoading) {
            extractTries++
            if (extractTries < 20) {
                main.postDelayed({ tryExtract(wv) }, 500)
            } else {
                pageLoading = false
                extract(wv)
            }
            return
        }
        extract(wv)
    }

    private fun extract(wv: WebView) {
        if (settled) return
        val js = SNAPSHOT_JS
            .replace("__MAX_TEXT__", MAX_TEXT.toString())
            .replace("__MAX_ELEMENTS__", MAX_ELEMENTS.toString())
        wv.evaluateJavascript(js) { raw ->
            val snap = parseSnapshot(raw)
            if (snap == null) {
                finish(Snapshot("", currentUrl, "", emptyList(), "❌ 页面内容读取失败"))
            } else {
                finish(snap.copy(note = downloadNote()))
            }
        }
    }

    private fun forceExtract(wv: WebView): Snapshot? {
        val f = CompletableFuture<Snapshot?>()
        main.post {
            val js = SNAPSHOT_JS
                .replace("__MAX_TEXT__", MAX_TEXT.toString())
                .replace("__MAX_ELEMENTS__", MAX_ELEMENTS.toString())
            try {
                wv.evaluateJavascript(js) { raw -> f.complete(parseSnapshot(raw)) }
            } catch (_: Throwable) {
                f.complete(null)
            }
        }
        return try {
            val snap = f.get(4, TimeUnit.SECONDS)
            snap?.copy(note = "⏱ 页面加载超时，以下是当前已加载内容。\n" + downloadNote())
        } catch (_: Exception) {
            null
        }
    }

    private fun finish(s: Snapshot) {
        if (settled) return
        settled = true
        lastSnapshot = s
        pending?.complete(s)
        pending = null
    }

    private fun downloadNote(): String = if (lastDownload.isBlank()) "" else "下载直链（未下载）：$lastDownload"

    private fun parseSnapshot(raw: String?): Snapshot? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            // evaluateJavascript 返回的是 JSON 字符串字面量：外层再包一层引号
            val text = if (raw.startsWith("\"")) JSONObject("{\"v\":$raw}").getString("v") else raw
            val o = JSONObject(text)
            val arr = o.optJSONArray("elements")
            val els = mutableListOf<Element>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    els.add(
                        Element(
                            index = e.optInt("i", i),
                            kind = e.optString("kind", "button"),
                            label = e.optString("label"),
                            target = e.optString("target"),
                        ),
                    )
                }
            }
            Snapshot(
                title = o.optString("title"),
                url = o.optString("url", currentUrl),
                text = o.optString("text"),
                elements = els,
            )
        } catch (e: Exception) {
            Logs.warn("[浏览器] 快照解析失败：${e.message}")
            null
        }
    }

    // ---------------- 注入 JS ----------------

    private val SNAPSHOT_JS = """
(function(){
  try {
    const root = document.querySelector('main,article') || document.body;
    if (!root) return JSON.stringify({title:document.title,url:location.href,text:'',elements:[]});
    const clone = root.cloneNode(true);
    clone.querySelectorAll('script,style,noscript,svg,iframe,canvas').forEach(e=>e.remove());
    let text = (clone.textContent||'')
      .replace(/\r/g,'')
      .replace(/[ \t\u00A0]+/g,' ')
      .replace(/\n{3,}/g,'\n\n')
      .trim();
    const els = [];
    const nodes = document.querySelectorAll('a[href],button,input,select,textarea,[role="button"],[onclick]');
    let i = 0;
    for (const el of nodes) {
      if (i >= __MAX_ELEMENTS__) break;
      const style = getComputedStyle(el);
      if (style.display==='none' || style.visibility==='hidden') continue;
      const tag = el.tagName.toLowerCase();
      let kind='button', label='', target='';
      if (tag==='a') {
        kind='link';
        label=(el.textContent||'').replace(/\s+/g,' ').trim();
        target=el.href||'';
        if(!label) label=target;
      } else if (tag==='input') {
        kind='input';
        label=(el.placeholder||el.getAttribute('aria-label')||el.name||el.type||'输入框');
        target=el.value||'';
      } else if (tag==='textarea') {
        kind='input';
        label=(el.placeholder||el.name||'文本域');
        target=el.value||'';
      } else if (tag==='select') {
        kind='select';
        label=(el.name||'下拉框');
      } else {
        kind='button';
        label=(el.textContent||el.getAttribute('aria-label')||'').replace(/\s+/g,' ').trim();
      }
      if (!label && kind!=='input') continue;
      el.setAttribute('data-ai-idx', String(i));
      els.push({i:i, kind:kind, label:label.slice(0,80), target:String(target).slice(0,300)});
      i++;
    }
    return JSON.stringify({title:document.title, url:location.href, text:text.slice(0,__MAX_TEXT__), elements:els});
  } catch(e) {
    return JSON.stringify({title:'',url:location.href,text:'',elements:[],error:String(e)});
  }
})()
    """.trimIndent()

    private val CLICK_JS = """
(function(){
  const el = document.querySelector('[data-ai-idx="__IDX__"]');
  if (!el) return 'notfound';
  const tag = el.tagName.toLowerCase();
  if (tag==='a' && el.target==='_blank' && el.href) { location.href = el.href; return 'ok'; }
  el.scrollIntoView({block:'center'});
  el.click();
  return 'ok';
})()
    """.trimIndent()

    private val TYPE_JS = """
(function(){
  const el = document.querySelector('[data-ai-idx="__IDX__"]');
  if (!el) return 'notfound';
  el.focus();
  const proto = el.constructor && el.constructor.prototype;
  const desc = proto && Object.getOwnPropertyDescriptor(proto,'value');
  if (desc && desc.set) desc.set.call(el, __TEXT__); else el.value = __TEXT__;
  el.dispatchEvent(new Event('input',{bubbles:true}));
  el.dispatchEvent(new Event('change',{bubbles:true}));
  if (__SUBMIT__) {
    if (el.form) {
      if (el.form.requestSubmit) el.form.requestSubmit(); else el.form.submit();
    } else {
      el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true}));
    }
  }
  return 'ok';
})()
    """.trimIndent()
}
