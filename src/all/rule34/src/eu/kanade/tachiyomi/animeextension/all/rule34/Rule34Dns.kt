package eu.kanade.tachiyomi.animeextension.all.rule34

import okhttp3.Dns
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 让 rule34.xxx 绕开 DNS 污染，固定解析到 Cloudflare 边缘。
 *
 * 实测：rule34.xxx / api.rule34.xxx / api-cdn.rule34.xxx / wimg.rule34.xxx 都解析到同一组
 * Cloudflare 边缘 IP；`api.rule34.xxx`（接口）与 `api-cdn.rule34.xxx`（图片 / 缩略图 / 视频）
 * 以 SNI=原域名握手后直接回源，不弹挑战；`wimg.rule34.xxx` 会弹 CF 挑战，插件里统一替换成 api-cdn。
 * 其它域名回退到 [Dns.SYSTEM]。
 */
internal object Rule34Dns : Dns {
    private val CF_IPS = listOf(
        "104.20.43.5",
        "172.66.156.23",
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
