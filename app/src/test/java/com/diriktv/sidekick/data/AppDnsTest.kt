package com.diriktv.sidekick.data

import com.diriktv.sidekick.R
import okhttp3.Dns
import okhttp3.DnsCache
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ByteString.Companion.decodeBase64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AppDnsTest {
    private val fromProvider = listOf(InetAddress.getByName("203.0.113.1"))
    private val fromSystem = listOf(InetAddress.getByName("198.51.100.1"))

    /** What the provider does next; counts how often it's asked. */
    private var provider: () -> List<InetAddress> = { fromProvider }
    private val asked = AtomicInteger()
    private var failures = 0
    private var now = 1_000L
    private val dns = FallbackDns({ asked.incrementAndGet(); provider() }, { fromSystem }, { now }) { failures++ }

    @Test
    fun unknownSavedProviderIsSystemDefault() {
        assertEquals(DnsProvider.SYSTEM, DnsProvider.of(null))
        assertEquals(DnsProvider.SYSTEM, DnsProvider.of("gone"))
        DnsProvider.entries.forEach { assertEquals(it, DnsProvider.of(it.key)) }
    }

    @Test
    fun providersAreReachedByIpOverHttps() {
        for (p in DnsProvider.entries - DnsProvider.SYSTEM) {
            assertTrue(p.url!!.toHttpUrl().isHttps)
            assertTrue(p.addresses.isNotEmpty())
            // A mistyped address would be looked up as a name.
            p.addresses.forEach { assertTrue(it, Regex("[0-9.]+|[0-9a-f:]+").matches(it)) }
        }
    }

    @Test
    fun localNamesAndAddressesStayOffPublicDns() {
        listOf("localhost", "nas", "tv.local", "TV.LAN", "box.home.arpa.", "192.168.1.20", "::1", "2606:4700::1").forEach { assertTrue(it, isLocalName(it)) }
        listOf("kick.com", "files.kick.com", "7tv.io", "localhost.example.com").forEach { assertFalse(it, isLocalName(it)) }
    }

    @Test
    fun usesTheProviderWhileItWorks() {
        repeat(3) { assertEquals(fromProvider, dns.lookup("kick.com")) }
        assertEquals(3, asked.get())
        assertEquals(0, failures)
    }

    @Test
    fun unreachableProviderFallsBackAndIsLeftAlone() {
        provider = { throw SocketTimeoutException() }
        repeat(5) { assertEquals(fromSystem, dns.lookup("kick.com")) }
        assertEquals(1, asked.get())
        assertEquals(1, failures)
    }

    @Test
    fun triesTheProviderAgainAndRecovers() {
        provider = { throw SocketTimeoutException() }
        dns.lookup("kick.com")
        provider = { fromProvider }
        now += FallbackDns.FIRST_RETRY_MS - 1
        assertEquals(fromSystem, dns.lookup("kick.com"))
        now += 1
        assertEquals(fromProvider, dns.lookup("kick.com"))
        assertEquals(fromProvider, dns.lookup("kick.com"))
    }

    @Test
    fun waitsLongerAfterEachFailureUpToALimit() {
        provider = { throw SocketTimeoutException() }
        dns.lookup("kick.com")
        for (wait in listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L)) {
            val before = asked.get()
            now += wait - 1
            dns.lookup("kick.com")
            assertEquals("asked again before $wait ms", before, asked.get())
            now += 1
            dns.lookup("kick.com")
            assertEquals("not asked again after $wait ms", before + 1, asked.get())
        }
    }

    @Test
    fun onlyOneLookupTestsAProviderThatWasDown() {
        provider = { throw SocketTimeoutException() }
        dns.lookup("kick.com")
        now += FallbackDns.FIRST_RETRY_MS
        val testing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        provider = { testing.countDown(); finish.await(5, TimeUnit.SECONDS); fromProvider }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val test = pool.submit<List<InetAddress>> { dns.lookup("kick.com") }
            assertTrue(testing.await(5, TimeUnit.SECONDS))
            assertEquals(fromSystem, dns.lookup("web.kick.com"))
            finish.countDown()
            assertEquals(fromProvider, test.get(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertEquals(2, asked.get())
    }

    @Test
    fun lookupsTimingOutTogetherCountOnce() {
        val together = CountDownLatch(4)
        provider = { together.countDown(); together.await(5, TimeUnit.SECONDS); throw SocketTimeoutException() }
        val pool = Executors.newFixedThreadPool(4)
        try {
            (1..4).map { pool.submit<List<InetAddress>> { dns.lookup("kick.com") } }.forEach { assertEquals(fromSystem, it.get(5, TimeUnit.SECONDS)) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(4, asked.get())
        now += FallbackDns.FIRST_RETRY_MS
        provider = { fromProvider }
        assertEquals(fromProvider, dns.lookup("kick.com"))
    }

    @Test
    fun aNameTheProviderWontAnswerDoesNotCountAgainstIt() {
        provider = { throw UnknownHostException() }
        assertEquals(fromSystem, dns.lookup("blocked.example"))
        provider = { listOf(InetAddress.getByName("0.0.0.0"), InetAddress.getByName("::")) }
        assertEquals(fromSystem, dns.lookup("blocked.example"))
        provider = { fromProvider }
        assertEquals(fromProvider, dns.lookup("kick.com"))
        assertEquals(0, failures)
    }

    @Test
    fun reportsAnUnknownHostWhenNobodyHasIt() {
        val nobody = FallbackDns({ throw UnknownHostException() }, { throw UnknownHostException(it) })
        assertThrows(UnknownHostException::class.java) { nobody.lookup("nope.example") }
    }

    @Test
    fun saysWhoReallyAnswered() {
        fun shown() = (dnsStatus(DnsProvider.CLOUDFLARE, dns.answer) as UiText.Res).id
        assertEquals(R.string.dns_unchecked, shown())
        dns.lookup("kick.com")
        assertEquals(R.string.dns_in_use, shown())

        // No address for the name: from an error, or 0.0.0.0. The next one is the provider's again.
        provider = { throw UnknownHostException() }
        dns.lookup("blocked.example")
        assertEquals(R.string.dns_in_use_no_address, shown())
        provider = { fromProvider }
        dns.lookup("kick.com")
        provider = { listOf(InetAddress.getByName("0.0.0.0")) }
        dns.lookup("blocked.example")
        assertEquals(R.string.dns_in_use_no_address, shown())

        // Unreachable, and then left alone for a while: the system's both times.
        provider = { throw SocketTimeoutException() }
        repeat(2) {
            dns.lookup("kick.com")
            assertEquals(R.string.dns_in_use_no_reply, shown())
        }
        provider = { fromProvider }
        now += FallbackDns.FIRST_RETRY_MS
        dns.lookup("kick.com")
        assertEquals(R.string.dns_in_use, shown())
    }

    @Test
    fun claimsNoAnswerWhenThereWasNone() {
        var fromIt: () -> List<InetAddress> = { fromProvider }
        val dns = FallbackDns({ fromIt() }, { throw UnknownHostException(it) })
        dns.lookup("kick.com")
        // Offline: the provider answered before, but nobody does now.
        fromIt = { throw SocketTimeoutException() }
        assertThrows(UnknownHostException::class.java) { dns.lookup("kick.com") }
        assertEquals(DnsAnswer.NOBODY, dns.answer)
        assertEquals(R.string.dns_no_answer, (dnsStatus(DnsProvider.CLOUDFLARE, dns.answer) as UiText.Res).id)
        // A name nobody has: the provider did answer.
        val typo = FallbackDns({ throw UnknownHostException() }, { throw UnknownHostException(it) })
        assertThrows(UnknownHostException::class.java) { typo.lookup("nope.example") }
        assertEquals(DnsAnswer.PROVIDER, typo.answer)
    }

    @Test
    fun systemDnsIsAlwaysItself() {
        for (a in DnsAnswer.entries) assertEquals(R.string.dns_in_use_system, (dnsStatus(DnsProvider.SYSTEM, a) as UiText.Res).id)
    }

    /** Answers DNS over HTTPS queries without a network: one A record, and nothing for AAAA. */
    private fun fakeServer(requests: AtomicInteger, code: Int = 200) = OkHttpClient.Builder().addInterceptor { chain ->
        requests.incrementAndGet()
        val query = chain.request().url.queryParameter("dns")!!.decodeBase64()!!
        val isA = query[query.size - 3].toInt() == 1
        val answer = Buffer()
            .write(query, 0, 2).writeShort(0x8180) // id; an answer without errors
            .writeShort(1).writeShort(if (isA) 1 else 0).writeInt(0) // one question, its answers
            .write(query, 12, query.size - 12)
        if (isA) answer.writeShort(0xC00C).writeShort(1).writeShort(1).writeInt(60).writeShort(4).write(fromProvider[0].address)
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_2).code(code).message("")
            .body(answer.readByteString().toResponseBody("application/dns-message".toMediaType())).build()
    }.build()

    @Test
    fun answersAreCachedUntilCleared() {
        for (p in DnsProvider.entries - DnsProvider.SYSTEM) {
            val requests = AtomicInteger()
            val cache = DnsCache()
            val doh: Dns = dnsOverHttps(p, fakeServer(requests), cache)
            repeat(3) { assertEquals(fromProvider, doh.lookup("kick.com")) }
            assertEquals(2, requests.get()) // A and AAAA, once each
            cache.evictAll()
            doh.lookup("kick.com")
            assertEquals(4, requests.get())
        }
    }

    @Test
    fun aProviderThatRefusesCountsAsUnreachable() {
        val doh = dnsOverHttps(DnsProvider.CLOUDFLARE, fakeServer(AtomicInteger(), code = 403), DnsCache())
        val e = assertThrows(IOException::class.java) { doh.lookup("kick.com") }
        assertFalse(e is UnknownHostException)
    }
}
