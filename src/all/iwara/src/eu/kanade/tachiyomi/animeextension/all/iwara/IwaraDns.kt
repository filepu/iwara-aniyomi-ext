package eu.kanade.tachiyomi.animeextension.all.iwara

import okhttp3.Dns
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 绕过 iwara.tv 的 DNS 污染：系统 DNS 对 *.iwara.tv 会返回被污染的假 IP，
 * 这里对所有 *.iwara.tv 域名固定返回实测可用的 Cloudflare 边缘 IP。
 *
 * 这些边缘 IP 以 SNI=原域名 握手时能命中 iwara.tv 的通配证书并回源
 * （主站、api、files/filesq、以及 30 个视频画质节点均实测 200/206），
 * 所以不需要与权威 A 记录一致；其它域名回退到 [Dns.SYSTEM]。
 */
internal object IwaraDns : Dns {
    private val CF_IPS = listOf(
        "172.66.170.170",
        "104.20.28.232",
    )

    private val cache = ConcurrentHashMap<String, List<InetAddress>>()

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.lowercase(Locale.US)
        if (host != "iwara.tv" && !host.endsWith(".iwara.tv")) {
            return Dns.SYSTEM.lookup(hostname)
        }
        return cache.getOrPut(host) {
            CF_IPS.map { ip ->
                InetAddress.getByAddress(host, ip.split('.').map { it.toInt().toByte() }.toByteArray())
            }
        }
    }
}
