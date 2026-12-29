package eu.kanade.tachiyomi.animeextension.all.zodgame

import okhttp3.Dns
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 绕过 zodgame.xyz 的 DNS 污染：
 * 系统 DNS 对 zodgame.xyz / www.zodgame.xyz 返回被污染的假 IP，
 * 这里固定解析到实测可用的 Cloudflare 边缘 IP（只给 IPv4）。
 *
 * CF 边缘以 SNI=原域名 握手时能回源（接口经 HTTP/1.1 实测 200 JSON）；
 * 其它域名（外链图床等）回退到 [Dns.SYSTEM]。
 */
internal object ZodDns : Dns {
    private val CF_IPS = listOf(
        "104.26.14.223",
        "104.26.15.223",
        "172.67.72.166",
    )

    private val cache = ConcurrentHashMap<String, List<InetAddress>>()

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.lowercase(Locale.US)
        if (host != "zodgame.xyz" && !host.endsWith(".zodgame.xyz")) {
            return Dns.SYSTEM.lookup(hostname)
        }
        return cache.getOrPut(host) {
            CF_IPS.map { ip ->
                InetAddress.getByAddress(host, ip.split('.').map { it.toInt().toByte() }.toByteArray())
            }
        }
    }
}
