package com.diriktv.sidekick.data

import com.diriktv.sidekick.R
import okhttp3.Dns
import okhttp3.DnsCache
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The DNS servers offered in Settings. [url] is the provider's DNS over HTTPS address and
 * [addresses] are its own published IPs, so reaching it never depends on the DNS being avoided.
 * [brand] is its name, which is the same in every language; the system's DNS has none.
 */
enum class DnsProvider(val key: String, private val brand: String?, val url: String?, val addresses: List<String>) {
    SYSTEM("system", null, null, emptyList()),
    // developers.cloudflare.com/1.1.1.1/ip-addresses and /encryption/dns-over-https
    CLOUDFLARE("cloudflare", "Cloudflare", "https://cloudflare-dns.com/dns-query",
        listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001")),
    // developers.google.com/speed/public-dns/docs/using and /docs/doh
    GOOGLE("google", "Google", "https://dns.google/dns-query",
        listOf("8.8.8.8", "8.8.4.4", "2001:4860:4860::8888", "2001:4860:4860::8844")),
    // quad9.net/service/service-addresses-and-features
    QUAD9("quad9", "Quad9", "https://dns.quad9.net/dns-query",
        listOf("9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9")),
    // umbrella.cisco.com/blog/enhancing-support-dns-encryption-with-dns-over-https
    OPENDNS("opendns", "OpenDNS", "https://dns.opendns.com/dns-query",
        listOf("208.67.222.222", "208.67.220.220", "2620:119:35::35", "2620:119:53::53")),
    // adguard-dns.io/en/public-dns.html
    ADGUARD("adguard", "AdGuard", "https://dns.adguard-dns.com/dns-query",
        listOf("94.140.14.14", "94.140.15.15", "2a10:50c0::ad1:ff", "2a10:50c0::ad2:ff"));

    val label: UiText get() = brand?.let { UiText.Plain(it) } ?: uiText(R.string.dns_system)

    /**
     * The provider's address. Not that Quad9 and AdGuard block sites: a name they won't answer is
     * looked up with the TV's own DNS, so here they don't.
     */
    val sub: UiText get() = addresses.firstOrNull()?.let { UiText.Plain(it) } ?: uiText(R.string.dns_system_about)

    companion object {
        /** The provider saved as [key]; anything unknown (a backup from a newer version) is [SYSTEM]. */
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

/**
 * Looks up addresses for everything the app connects to, through the provider picked in Settings →
 * Playback → DNS server. It asks over HTTPS, because some internet providers answer plain DNS
 * themselves whichever server it was meant for.
 */
object AppDns : Dns {
    private var provider = DnsProvider.SYSTEM

    /** Null for the system's own DNS. Replaced whole on a change, which also forgets cached answers and back-off. */
    @Volatile private var resolver: Dns? = null

    /**
     * Only for asking the DNS provider. Not [KickApi.http]: that one looks names up here (it would
     * go round in circles) and adds Kick's headers.
     */
    private val client = lazy {
        OkHttpClient.Builder()
            // Someone is waiting on this, and the system's DNS is there to fall back on.
            .connectTimeout(2, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS)
            // They all go to one host; queued lookups would wait beyond the timeout above.
            .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = maxRequests })
            .build()
    }

    /** Sets the provider at start-up, before the first request. Does no work until a lookup needs it. */
    @Synchronized fun use(p: DnsProvider) {
        provider = p
        resolver = if (p == DnsProvider.SYSTEM) null else {
            val cache = DnsCache(maxEntryCount = 200)
            val doh by lazy { dnsOverHttps(p, client.value, cache) }
            FallbackDns({ doh.lookup(it) }, Dns.SYSTEM) {
                // The next try should be a real one, on a new connection.
                cache.evictAll()
                client.value.connectionPool.evictAll()
            }
        }
    }

    /** The viewer picked another provider: idle connections to addresses the old one gave are dropped too. */
    fun switchTo(p: DnsProvider) {
        use(p)
        // Closing connections counts as network use, which isn't allowed on the main thread.
        thread(name = "dns-switch") { KickApi.http.connectionPool.evictAll() }
    }

    /** Another network may get different answers, and may reach a provider the last one couldn't. */
    @Synchronized fun networkChanged() {
        use(provider)
        if (client.isInitialized()) client.value.connectionPool.evictAll()
    }

    override fun lookup(hostname: String): List<InetAddress> =
        (resolver?.takeUnless { isLocalName(hostname) } ?: Dns.SYSTEM).lookup(hostname)
}

private val LOCAL_SUFFIXES = listOf(".local", ".localhost", ".lan", ".home", ".internal", ".home.arpa")

/** Names only the home network can answer for, and plain IP addresses: a public DNS server is no help with these. */
internal fun isLocalName(hostname: String): Boolean {
    val host = hostname.trimEnd('.').lowercase()
    return '.' !in host || ':' in host || host.all { it.isDigit() || it == '.' } || LOCAL_SUFFIXES.any { host.endsWith(it) }
}

/** [cache] keeps each answer for as long as it's valid, between 10 seconds and 5 minutes. */
internal fun dnsOverHttps(provider: DnsProvider, client: OkHttpClient, cache: DnsCache): Dns =
    DnsOverHttps.Builder()
        .client(client)
        .url(provider.url!!.toHttpUrl())
        .bootstrapDnsHosts(provider.addresses.map { InetAddress.getByName(it) }) // IPs, so nothing is looked up
        .cache(cache)
        // Local names never get here (isLocalName), so skip loading the list it would check them against.
        .resolvePrivateAddresses(true)
        .build()

/**
 * Asks [primary], and [system] when that fails, so a blocked DNS provider never takes the app
 * offline. After a failure everything goes to [system] for a while, instead of every connection
 * waiting out a timeout first; then a single lookup tries [primary] again. [onFailed] runs when
 * [primary] couldn't be reached.
 */
internal class FallbackDns(
    private val primary: Dns,
    private val system: Dns,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onFailed: () -> Unit = {},
) : Dns {
    /** Failed tries in a row; 0 while [primary] is working. */
    private var failures = 0
    private var retryAt = 0L

    override fun lookup(hostname: String): List<InetAddress> {
        if (!mayTry()) return system.lookup(hostname)
        val found = try {
            primary.lookup(hostname).also { worked() }
        } catch (_: UnknownHostException) {
            // It answered, just not with an address for this name.
            worked()
            emptyList()
        } catch (_: IOException) {
            failed()
            emptyList()
        }
        // Filtering providers answer 0.0.0.0 for what they block.
        return found.filterNot { it.isAnyLocalAddress }.ifEmpty { system.lookup(hostname) }
    }

    @Synchronized private fun mayTry(): Boolean {
        if (failures == 0) return true
        if (nowMs() < retryAt) return false
        // Counted as failed until it works, so the lookups alongside this one don't wait on it too.
        backOff()
        return true
    }

    @Synchronized private fun worked() { failures = 0 }

    private fun failed() {
        // Several lookups often time out together; that's one failure.
        synchronized(this) { if (failures == 0) backOff() }
        onFailed()
    }

    private fun backOff() {
        failures++
        retryAt = nowMs() + (FIRST_RETRY_MS shl (failures - 1).coerceAtMost(4)).coerceAtMost(MAX_RETRY_MS)
    }

    companion object {
        const val FIRST_RETRY_MS = 30_000L
        const val MAX_RETRY_MS = 5 * 60_000L
    }
}
