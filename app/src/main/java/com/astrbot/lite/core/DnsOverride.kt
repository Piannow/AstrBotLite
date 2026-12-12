package com.astrbot.lite.core

import okhttp3.Dns
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * App 层直连 DNS 覆盖（1.7.416）：
 * 对 github 等国内「直连慢但可访问」的域名，用内置可达 IP 池直接解析连接——
 * 不走镜像、不干等系统 DNS。未命中的域名完全回退系统解析，不影响其它站点。
 *
 * 原理：OkHttp 对同一个域名返回多个 IP 时自动逐个尝试（happy-eyeballs 快速切换），
 * 一个 IP 不通立刻换下一个，避免被 DNS 污染解析到不通的地址后干等超时。
 *
 * 数据来源：GitHub520 / ineo6 社区维护的可达 IP 池（GitHub 的 fastly IP 段稳定，hosts 直连可靠）。
 * Steam 不在覆盖内：其 Akamai 边缘 IP 轮换快，且本环境靠 Steam++ 加速器(127.0.0.1 SNI 代理)转发，
 * App 内无法稳定直连，已放弃覆盖、交回系统 DNS。
 */
object DnsOverride : Dns {

    /** 精确域名 → 可达 IP 池（多个，OkHttp 自动切换） */
    private val exact = mapOf(
        "github.com" to ip(
            "140.82.112.4", "140.82.113.4", "140.82.114.4",
            "140.82.112.3", "140.82.113.3", "140.82.114.3",
            "20.205.243.168",
        ),
        "www.github.com" to ip("140.82.112.4", "140.82.113.4", "140.82.114.4", "20.205.243.168"),
        "api.github.com" to ip("140.82.112.6", "140.82.113.6", "140.82.114.6", "20.205.243.168"),
        "central.github.com" to ip("140.82.112.22", "140.82.113.22", "140.82.114.22"),
        "gist.github.com" to ip("140.82.112.3", "140.82.113.3", "140.82.114.3", "20.205.243.166"),
        "alive.github.com" to ip("140.82.114.25", "140.82.112.25", "140.82.113.25"),
        "education.github.com" to ip("140.82.114.22", "140.82.112.22", "140.82.113.22"),
        // 归档/压缩包下载实际落在这个域名上（github.com/owner/repo/archive/... 会 302 过来），
        // 不覆盖它的话插件安装下载走系统 DNS，容易被污染到很慢的地址
        "codeload.github.com" to ip(
            "172.182.252.132",
            "140.82.112.9", "140.82.113.9", "140.82.114.9",
        ),
        // githubusercontent 一组（fastly，185.199.108-111.133 任一可达）
        "raw.githubusercontent.com" to ip("185.199.108.133", "185.199.109.133", "185.199.110.133", "185.199.111.133"),
        "user-images.githubusercontent.com" to ip(
            "185.199.108.133", "185.199.109.133", "185.199.110.133", "185.199.111.133",
        ),
        "private-user-images.githubusercontent.com" to ip(
            "185.199.108.133", "185.199.109.133", "185.199.110.133", "185.199.111.133",
        ),
        "avatars.githubusercontent.com" to ip(
            "185.199.108.133", "185.199.109.133", "185.199.110.133", "185.199.111.133",
        ),
        "camo.githubusercontent.com" to ip(
            "185.199.108.133", "185.199.109.133", "185.199.110.133", "185.199.111.133",
        ),
        "favicons.githubusercontent.com" to ip(
            "185.199.108.133", "185.199.109.133", "185.199.110.133", "185.199.111.133",
        ),
        "repository-images.githubusercontent.com" to ip(
            "185.199.108.133", "185.199.109.133", "185.199.110.133", "185.199.111.133",
        ),
    )

    /** 域名后缀 → IP 池（命中则所有该后缀子域名都用这组可达 IP） */
    private val suffix = mapOf(
        "githubusercontent.com" to ip(
            "185.199.108.133", "185.199.109.133", "185.199.110.133", "185.199.111.133",
        ),
    )

    /** 已解析缓存：hostname → 是否命中覆盖，避免重复查表开销 */
    private val hitCache = ConcurrentHashMap<String, Boolean>()

    private fun ip(vararg addr: String): List<InetAddress> =
        addr.mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }

    override fun lookup(hostname: String): List<InetAddress> {
        val h = hostname.trim().lowercase().trimEnd('.')
        if (h.isEmpty()) return Dns.SYSTEM.lookup(hostname)

        // 精确命中优先
        exact[h]?.let { ips ->
            if (ips.isNotEmpty()) {
                hitCache[h] = true
                return ips
            }
        }

        // 后缀命中（如 avatars0.githubusercontent.com / objects.githubusercontent.com）
        val dot = h.lastIndexOf('.')
        val secondLast = h.lastIndexOf('.', dot - 1)
        if (secondLast > 0) {
            val tail = h.substring(secondLast + 1)
            suffix[tail]?.let { ips ->
                if (ips.isNotEmpty()) {
                    hitCache[h] = true
                    return ips
                }
            }
        }

        // 未命中 → 完全回退系统 DNS
        return Dns.SYSTEM.lookup(hostname)
    }
}
