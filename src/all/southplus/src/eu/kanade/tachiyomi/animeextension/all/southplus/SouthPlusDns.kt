package eu.kanade.tachiyomi.animeextension.all.southplus

import okhttp3.Dns
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 绕过 south-plus.net 的 DNS 污染：
 * 系统 DNS 对 apex / img 等子域返回被污染的假 IP（还会带假 IPv6），
 * 这里把 *.south-plus.net 固定解析到实测可用的 Cloudflare 边缘 IP（只给 IPv4）。
 *
 * 边缘以 SNI=原域名 握手时能命中 south-plus.net 的证书并回源（主站 / 附件图均 200），
 * 其它域名（例如帖子里的外链图床）回退到 [Dns.SYSTEM]。
 */
internal object SouthPlusDns : Dns {
    private val CF_IPS = listOf(
        "104.21.43.10",
        "172.67.215.174",
    )

    private val cache = ConcurrentHashMap<String, List<InetAddress>>()

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.lowercase(Locale.US)
        if (host != "south-plus.net" && !host.endsWith(".south-plus.net")) {
            return Dns.SYSTEM.lookup(hostname)
        }
        return cache.getOrPut(host) {
            CF_IPS.map { ip ->
                InetAddress.getByAddress(host, ip.split('.').map { it.toInt().toByte() }.toByteArray())
            }
        }
    }
}
