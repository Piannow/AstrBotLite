package com.astrbot.lite.core

import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 联网搜索 + 纯文本读取（只输出文字，不含图片，方便无视觉能力的模型阅读）。
 *
 * 仅服务模型工具：web_search（多查询并行搜索）/ web_fetch（读取指定网页）。
 * 网页正文由 Jsoup 解析：剔除脚本 / 样式 / 图片 / 导航，按块级元素换行，最多读取 maxChars 字。
 */
object WebSearch {
    data class Result(val title: String, val url: String, val snippet: String)

    /** 网页正文缓存 5 分钟：多轮检索时同一网址不重复下载 */
    private const val CACHE_TTL_MS = 5 * 60 * 1000L
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val pageCache = ConcurrentHashMap<String, Pair<String, Long>>()

    /** 并行抓取网页的线程池（AI 多轮联网时同时读多页） */
    private val pool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "websearch-fetch").apply { isDaemon = true }
    }
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        // 1.7.416：github / steam 等直连慢的域名走内置可达 IP 池，直接解析连接
        .dns(DnsOverride)
        .build()

    private val blockTags = setOf(
        "p", "div", "section", "article", "main", "h1", "h2", "h3", "h4", "h5", "h6",
        "li", "tr", "blockquote", "pre", "table", "ul", "ol", "dl", "dt", "dd", "figure", "figcaption",
    )

    /** 联网资料源（供模型引用） */
    data class Source(val title: String, val url: String, val text: String)

    /**
     * AI 联网：多个查询**并行**搜索，去重后**并行**抓取正文。
     * 同一域名最多取 2 条，总数不超过 [maxSources]；每条正文最多 [maxChars] 字。
     */
    fun gather(queries: List<String>, perQuery: Int, maxChars: Int, maxSources: Int = 4): List<Source> {
        val qs = queries.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(3)
        if (qs.isEmpty()) return emptyList()

        val searchFutures = qs.map { q -> pool.submit(Callable { search(q, perQuery + 2) }) }
        val picked = mutableListOf<Result>()
        val seenUrl = HashSet<String>()
        val perDomain = HashMap<String, Int>()
        for (f in searchFutures) {
            val results = try {
                f.get(20, TimeUnit.SECONDS)
            } catch (e: Exception) {
                Logs.warn("[联网] 并行搜索失败：${e.message}")
                continue
            }
            for (r in results) {
                if (picked.size >= maxSources) break
                if (!seenUrl.add(r.url)) continue
                val host = runCatching { java.net.URI(r.url).host.orEmpty() }.getOrDefault("")
                if (host.isNotBlank() && (perDomain[host] ?: 0) >= 2) continue
                perDomain[host] = (perDomain[host] ?: 0) + 1
                picked.add(r)
            }
        }
        return fetchAll(picked, maxChars)
    }

    /** 读取单个网址（AI 直接指定页面时） */
    fun readSource(url: String, maxChars: Int): Source? = fetchAll(listOf(Result("", url, "")), maxChars).firstOrNull()

    /** 并行抓取正文，失败的条目直接丢弃 */
    private fun fetchAll(results: List<Result>, maxChars: Int): List<Source> {
        val futures = results.map { r -> pool.submit(Callable { r to fetchCached(r.url, maxChars) }) }
        val out = mutableListOf<Source>()
        for (f in futures) {
            val (r, body) = try {
                f.get(25, TimeUnit.SECONDS)
            } catch (e: Exception) {
                Logs.warn("[联网] 并行抓取失败：${e.message}")
                continue
            }
            if (body.isBlank() || body.startsWith("❌")) continue
            val title = r.title.ifBlank { body.lineSequence().firstOrNull()?.removePrefix("📄 ")?.trim().orEmpty() }
            // 360 结果是 so.com 跳转链接：引用时用 pageText 里跟随后的真实地址
            val realUrl = body.lineSequence().firstOrNull { it.startsWith("🔗 ") }
                ?.removePrefix("🔗 ")?.trim().orEmpty().ifBlank { r.url }
            out.add(Source(title.ifBlank { realUrl }, realUrl, body.substringAfter("\n\n", body)))
        }
        return out
    }

    /** 带缓存的正文抓取（同一个网址在多轮检索中不重复下载） */
    private fun fetchCached(url: String, maxChars: Int): String {
        val hit = pageCache[url]
        if (hit != null && System.currentTimeMillis() - hit.second < CACHE_TTL_MS) return hit.first
        val text = pageText(url, maxChars)
        pageCache[url] = text to System.currentTimeMillis()
        if (pageCache.size > 60) pageCache.keys.take(20).forEach { pageCache.remove(it) }
        return text
    }

    // ---------------- 搜索：360 优先，必应兜底 ----------------

    private fun search(q: String, limit: Int): List<Result> {
        val enc = try {
            URLEncoder.encode(q, "UTF-8")
        } catch (_: Exception) {
            q
        }
        // 360 优先：必应在国内网络对「股价 / 实时」这类查询经常只返回品牌官网，换个关键词也是同样几页
        runCatching { so360("https://www.so.com/s?q=$enc&ie=utf-8", limit) }
            .getOrDefault(emptyList())
            .takeIf { it.isNotEmpty() }
            ?.let { return it }
        val rss = listOf(
            "https://www.bing.com/search?format=rss&count=$limit&q=$enc",
            "https://cn.bing.com/search?format=rss&count=$limit&q=$enc",
        )
        for (u in rss) {
            runCatching { bingRss(u, limit) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return runCatching { bingHtml("https://www.bing.com/search?q=$enc&count=$limit", limit) }
            .getOrDefault(emptyList())
    }

    /** 360 搜索结果：li.res-list → h3.res-title a；链接是 so.com 跳转，抓取时自动跟到真实地址 */
    private fun so360(url: String, limit: Int): List<Result> {
        val doc = Jsoup.parse(ByteArrayInputStream(fetchBytes(url)?.bytes ?: return emptyList()), null, url)
        val out = mutableListOf<Result>()
        for (li in doc.select("li.res-list")) {
            if (out.size >= limit) break
            // 跳过推广位（带 data-tuiguang 属性）
            if (li.hasAttr("data-tuiguang")) continue
            val a = li.selectFirst("h3.res-title a") ?: li.selectFirst("h3 a") ?: continue
            val link = a.absUrl("href").ifBlank { a.attr("href") }
            if (!link.startsWith("http")) continue
            val title = a.text().trim()
            if (title.isBlank()) continue
            val snippet = li.selectFirst("p.res-desc, .res-desc, .res-comm-con")?.text().orEmpty()
            out.add(Result(title, link, snippet))
        }
        return out
    }

    private fun bingRss(url: String, limit: Int): List<Result> {
        val bytes = fetchBytes(url)?.bytes ?: return emptyList()
        val doc = Jsoup.parse(ByteArrayInputStream(bytes), null, "", Parser.xmlParser())
        return doc.select("item").mapNotNull { item ->
            val link = item.selectFirst("link")?.text().orEmpty()
            if (link.isBlank()) {
                null
            } else {
                Result(
                    title = item.selectFirst("title")?.text().orEmpty(),
                    url = link,
                    snippet = item.selectFirst("description")?.text().orEmpty(),
                )
            }
        }.take(limit)
    }

    private fun bingHtml(url: String, limit: Int): List<Result> {
        val bytes = fetchBytes(url)?.bytes ?: return emptyList()
        val doc = Jsoup.parse(ByteArrayInputStream(bytes), null, url)
        return doc.select("li.b_algo").mapNotNull { li ->
            val a = li.selectFirst("h2 a") ?: return@mapNotNull null
            val link = a.absUrl("href").ifBlank { a.attr("href") }
            if (link.isBlank()) {
                null
            } else {
                Result(
                    title = a.text(),
                    url = link,
                    snippet = li.selectFirst(".b_caption p, .b_snippet")?.text().orEmpty(),
                )
            }
        }.take(limit)
    }

    // ---------------- 网页转纯文本（lynx/w3m dump 风格） ----------------

    private fun pageText(url: String, maxChars: Int): String {
        // 360 的跳转链接回的是「meta refresh / JS 跳转」过渡页，OkHttp 不会跟，这里手动跟最多 3 跳
        var current = url
        var fetched = fetchBytes(current) ?: return "❌ 读取失败：$url（网络异常或站点拒绝访问）"
        var hops = 0
        while (hops < 3) {
            val next = metaRefreshTarget(fetched) ?: break
            current = next
            fetched = fetchBytes(current) ?: return "❌ 读取失败：$current（网络异常或站点拒绝访问）"
            hops++
        }
        val doc = try {
            Jsoup.parse(ByteArrayInputStream(fetched.bytes), null, fetched.url)
        } catch (e: Exception) {
            Logs.warn("[联网] 网页解析失败：${e.message}")
            return "❌ 网页解析失败：$url"
        }
        doc.select("script,style,noscript,svg,iframe,canvas,form,footer,nav,aside,header,img,video,audio").remove()
        val sb = StringBuilder()
        collectText(doc.body() ?: doc, sb)
        val text = normalize(sb.toString())
        if (text.isBlank()) return "❌ 页面没有可读文字（可能是纯图片/视频页）：$url"
        val cut = text.length > maxChars
        return buildString {
            val title = doc.title()
            if (title.isNotBlank()) append("📄 ").append(title).append('\n')
            // 用跳转后的真实地址（360 结果是 so.com 跳转链接，引用时要给原始网址）
            append("🔗 ").append(fetched.url).append("\n\n")
            append(if (cut) text.take(maxChars) else text)
            if (cut) append("\n\n…（已截断，原文 ").append(text.length).append(" 字）")
        }
    }

    /** 过渡页里的跳转目标（meta refresh / window.location），只对小页面生效，避免误跟正文脚本 */
    private fun metaRefreshTarget(fetched: Fetched): String? {
        val size = fetched.bytes.size
        if (size > 20_000) return null
        val text = String(fetched.bytes, Charsets.UTF_8)
        if (size < 8_000) {
            JS_REDIRECT.find(text)?.groupValues?.getOrNull(1)
                ?.takeIf { it.startsWith("http") }
                ?.let { return it }
        }
        return META_REFRESH.find(text)?.groupValues?.getOrNull(1)?.takeIf { it.startsWith("http") }
    }

    private val META_REFRESH = Regex(
        """content\s*=\s*["'][^"']*?url\s*=\s*['"]?([^"'>\s]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val JS_REDIRECT = Regex(
        """location\.(?:replace|href)\s*\(?\s*=?\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )

    /** 递归收集文字：块级元素前后换行，列表项加「- 」 */
    private fun collectText(node: Node, sb: StringBuilder) {
        for (child in node.childNodes()) {
            when (child) {
                is TextNode -> sb.append(child.text())
                is Element -> {
                    val tag = child.tagName()
                    if (tag == "br") {
                        sb.append('\n')
                        continue
                    }
                    val block = tag in blockTags
                    if (block && sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
                    if (tag == "li" && sb.isNotEmpty() && sb.last() == '\n') sb.append("- ")
                    collectText(child, sb)
                    if (block && sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
                }
            }
        }
    }

    private fun normalize(raw: String): String = raw
        .replace("\r", "")
        .replace(Regex("[ \\t\\u00A0\\u3000]+"), " ")
        .replace(Regex(" ?\\n ?"), "\n")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    /** 一次抓取的结果：字节 + 跟随跳转后的真实地址 */
    private class Fetched(val bytes: ByteArray, val url: String)

    /** 拉取字节（上限 4MB，防止超大页面拖垮内存） */
    private fun fetchBytes(url: String): Fetched? = try {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Logs.warn("[联网] HTTP ${resp.code}：$url")
                null
            } else {
                val body = resp.body?.bytes()
                val finalUrl = resp.request.url.toString()
                when {
                    body == null -> null
                    body.size > 4 * 1024 * 1024 -> Fetched(body.copyOf(4 * 1024 * 1024), finalUrl)
                    else -> Fetched(body, finalUrl)
                }
            }
        }
    } catch (e: Exception) {
        Logs.warn("[联网] 请求失败 ${url.take(80)}：${e.message}")
        null
    }
}
