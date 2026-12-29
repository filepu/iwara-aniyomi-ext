package eu.kanade.tachiyomi.animeextension.all.rule34

import okhttp3.Dns
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 让 rule34.xxx 绕开 DNS 污染，固定解析到 Cloudflare 边缘。
 *
 * 实测：rule34.xxx 全域都在同一组 Cloudflare 边缘 IP 上；`api.rule34.xxx`（接口）以 SNI=api.rule34.xxx
 * 握手最稳（多个 CF 边缘 IP 实测 200、无挑战）；`api-cdn.rule34.xxx` / `rule34.xxx` / `wimg.rule34.xxx`
 * 的 SNI 会被按 IP 间歇性丢弃，所以这里给一组 CF 边缘 IP 让 OkHttp 按路由逐个重试，
 * 媒体请求另由 [Rule34LocalProxy] 走 SNI=api + Host=api-cdn 的同区前置回源。
 * 其它域名回退到 [Dns.SYSTEM]。
 */
internal object Rule34Dns : Dns {
    private val CF_IPS = listOf(
        "104.20.43.5",
        "172.66.156.23",
        "104.21.43.10",
        "104.21.96.1",
        "172.66.170.170",
        "104.20.28.232",
    )

    private val cache = ConcurrentHashMap<String, List<InetAddress>>()

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.lowercase(Locale.US)
        if (host != "rule34.xxx" && !host.endsWith(".rule34.xxx")) {
            return Dns.SYSTEM.lookup(hostname)
        }
        return cache.getOrPut(host) {
            CF_IPS.map { ip ->
                InetAddress.getByAddress(host, ip.split('.').map { it.toInt().toByte() }.toByteArray())
            }
        }
    }
}
