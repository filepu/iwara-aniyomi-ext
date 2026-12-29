package eu.kanade.tachiyomi.animeextension.all.mhh1

import okhttp3.Dns
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 让 mhh1 走 Cloudflare 边缘而不是系统 DNS 解析出的 HMOECDN 源站：
 * 源站对非浏览器请求会 302 / 403 到 /sign 拦截，CF 边缘（HTTP/2 + 浏览器 UA）实测直接 200。
 *
 * 只映射 `www.mhh1.com`（裸域 mhh1.com 在 CF 上没有证书，不能指过去）；
 * 其它域名（外链图床、i.hmoe.link 等）回退到 [Dns.SYSTEM]。
 */
internal object MoeFantasyDns : Dns {
    private val CF_IPS = listOf(
        "104.21.96.1",
        "172.67.72.166",
    )

    private val cache = ConcurrentHashMap<String, List<InetAddress>>()

    override fun lookup(hostname: String): List<InetAddress> {
        if (!hostname.equals("www.mhh1.com", ignoreCase = true)) {
            return Dns.SYSTEM.lookup(hostname)
        }
        val host = "www.mhh1.com"
        return cache.getOrPut(host) {
            CF_IPS.map { ip ->
                InetAddress.getByAddress(host, ip.split('.').map { it.toInt().toByte() }.toByteArray())
            }
        }
    }
}
