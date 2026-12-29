package com.lagradost.cloudstream3.linux

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.insecureApp
import com.lagradost.nicehttp.ignoreAllSSLErrors
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.dnsoverhttps.DnsOverHttps
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Configures the shared clients extensions use (`app`, `insecureApp`), like upstream's
 * Requests.initClient, plus what desktop networks need in practice:
 * - HTTP cache and bounded timeouts, so one dead host can't stall a provider
 * - a persistent cookie store (Android's WebView cookie manager plays this role there);
 *   sites that set session or signed cookies need them on the next request
 * - DNS-over-HTTPS with automatic fallback to system DNS when the resolver is slow/blocked
 * - IPv4-first addresses, avoiding long hangs on networks with broken IPv6
 * - one retry on connection resets
 */
object Network {
    lateinit var client: OkHttpClient
        private set
    val cookies by lazy { PersistentCookieJar(File(AppDirs.data, "network/cookies.json")) }

    /** Extensions' android.webkit.CookieManager reads and writes the same cookie store as the app's requests. */
    private val webCookies = object : android.webkit.CookieManager.Backend {
        override fun getCookie(url: String): String? = url.toHttpUrlOrNull()?.let { u ->
            cookies.loadForRequest(u).joinToString("; ") { "${it.name}=${it.value}" }
        }
        override fun setCookie(url: String, value: String) {
            val u = url.toHttpUrlOrNull() ?: return
            okhttp3.Cookie.parse(u, value)?.let { cookies.saveFromResponse(u, listOf(it)) }
        }
        override fun removeAll() = cookies.clear()
    }

    /**
     * Whether the internet can be reached: a network is connected and a well-known address answers (any answer
     * counts). Asked only after something failed to load, to tell "you're offline" from "that site is down".
     */
    suspend fun online(): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val connected = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().asSequence().any { it.isUp && !it.isLoopback && it.interfaceAddresses.isNotEmpty() }
        }.getOrDefault(true)
        if (!connected) return@withContext false
        val probes = System.getProperty("cs.online.check")?.let { listOf(it) }
            ?: listOf("https://www.gstatic.com/generate_204", "https://one.one.one.one/")
        val quick = client.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
        probes.any { url ->
            runCatching { quick.newCall(okhttp3.Request.Builder().url(url).head().build()).execute().use { true } }.getOrDefault(false)
        }
    }

    fun init() {
        android.webkit.CookieManager.backend = webCookies
        // NewPipe Extractor, as the official app sets it up (YouTube extensions call it directly).
        runCatching { org.schabi.newpipe.extractor.NewPipe.init(com.lagradost.cloudstream3.DownloaderTestImpl.getInstance()) }
        val cache = Cache(File(Platform.context.getCacheDir(), "http_cache"), 100L * 1024 * 1024)
        val dispatcher = Dispatcher().apply {
            maxRequests = 128
            maxRequestsPerHost = 16
        }
        val base = OkHttpClient.Builder()
            .cache(cache)
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(32, 90, TimeUnit.SECONDS))
            .cookieJar(cookies)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(RetryOnReset)
            .apply {
                // CS_HTTP_LOG=1: every request and its answer on stderr (for finding why an extension fails).
                if (System.getenv("CS_HTTP_LOG") == "1") addNetworkInterceptor { chain ->
                    val req = chain.request()
                    System.err.println("HTTP> ${req.method} ${req.url} ${req.headers.names().joinToString(",")}")
                    val res = chain.proceed(req)
                    val peek = runCatching { res.peekBody(400).string().replace('\n', ' ') }.getOrDefault("")
                    System.err.println("HTTP< ${res.code} ${req.url.host}${req.url.encodedPath} ${peek.take(300)}")
                    res
                }
            }
            .build()
        client = base.newBuilder().dns(SmartDns(base, Settings.dns, Settings.dnsFallback)).build()
        app.baseClient = client
        insecureApp.baseClient = client.newBuilder().ignoreAllSSLErrors().build()
    }

    /**
     * Resilient DNS for desktop networks. A selected DoH resolver falls back to system DNS;
     * when System is selected (or that fallback also fails), Cloudflare DoH is the last resort.
     * This matters on macOS networks whose configured resolver intermittently returns
     * UnknownHostException for otherwise reachable hosts.
     */
    private class SmartDns(bootstrap: OkHttpClient, provider: DnsProvider, private val fallback: Boolean) : Dns {
        private val dohClient = bootstrap.newBuilder().callTimeout(4, TimeUnit.SECONDS).build()
        private val doh: Dns? = provider.url?.let { url ->
            DnsOverHttps.Builder()
                .client(dohClient)
                .url(url.toHttpUrl())
                .bootstrapDnsHosts(provider.ips.map { InetAddress.getByName(it) })
                .build()
        }
        private val lastResortDoh: Dns by lazy {
            DnsOverHttps.Builder()
                .client(dohClient)
                .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
                .bootstrapDnsHosts(listOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("1.0.0.1")))
                .build()
        }
        @Volatile private var degradedUntil = 0L

        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = when {
                doh == null || (fallback && System.currentTimeMillis() < degradedUntil) -> {
                    try {
                        Dns.SYSTEM.lookup(hostname)
                    } catch (systemError: IOException) {
                        if (!fallback) throw systemError
                        try {
                            System.err.println("W/dns: system DNS failed for $hostname ($systemError); trying Cloudflare DoH")
                            lastResortDoh.lookup(hostname)
                        } catch (dohError: IOException) {
                            systemError.addSuppressed(dohError)
                            throw systemError
                        }
                    }
                }
                else -> try {
                    doh.lookup(hostname)
                } catch (dohError: IOException) {
                    if (!fallback) throw dohError
                    System.err.println("W/dns: DNS-over-HTTPS failed for $hostname ($dohError); trying system DNS")
                    degradedUntil = System.currentTimeMillis() + 60_000
                    try {
                        Dns.SYSTEM.lookup(hostname)
                    } catch (systemError: IOException) {
                        try {
                            System.err.println("W/dns: system DNS also failed for $hostname ($systemError); trying Cloudflare DoH")
                            lastResortDoh.lookup(hostname)
                        } catch (lastResortError: IOException) {
                            dohError.addSuppressed(systemError)
                            dohError.addSuppressed(lastResortError)
                            throw dohError
                        }
                    }
                }
            }
            // IPv4 first: try IPv6 only after every IPv4 address.
            return addresses.sortedBy { if (it is Inet4Address) 0 else 1 }
        }
    }

    private object RetryOnReset : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            return try {
                chain.proceed(request)
            } catch (e: IOException) {
                val reset = e.message?.contains("reset", ignoreCase = true) == true ||
                    e is java.io.EOFException || e.javaClass.simpleName == "StreamResetException"
                if (!reset || request.method != "GET" || chain.call().isCanceled()) throw e
                chain.proceed(request)
            }
        }
    }
}

/** Cookie store persisted to disk; session cookies live until the app exits. */
class PersistentCookieJar(private val file: File) : CookieJar {
    private val store = ConcurrentHashMap<String, Cookie>()
    private val persistent = ConcurrentHashMap<String, Boolean>()

    init {
        runCatching {
            val source = Os.freshest(file)
            if (!source.exists()) return@runCatching
            val array = JSONArray(source.readText())
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val cookie = Cookie.Builder().name(o.getString("name")).value(o.getString("value"))
                    .apply { if (o.optBoolean("hostOnly")) hostOnlyDomain(o.getString("domain")) else domain(o.getString("domain")) }
                    .path(o.getString("path")).expiresAt(o.getLong("expiresAt"))
                    .apply { if (o.optBoolean("secure")) secure(); if (o.optBoolean("httpOnly")) httpOnly() }
                    .build()
                if (cookie.expiresAt > System.currentTimeMillis()) put(cookie, persist = true)
            }
        }.onFailure { System.err.println("W/cookies: couldn't read cookie store: $it") }
    }

    private fun key(c: Cookie) = "${c.domain}|${c.path}|${c.name}"

    /** Keep the cookie and its persistence flag in sync across concurrent OkHttp calls. */
    @Synchronized
    private fun put(cookie: Cookie, persist: Boolean) {
        val key = key(cookie)
        store[key] = cookie
        persistent[key] = persist
    }

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        cookies.forEach { put(it, it.persistent) }
        if (cookies.any { it.persistent }) save()
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> = synchronized(this) {
        val now = System.currentTimeMillis()
        // Remove the companion metadata only when the matching expired cookie was removed.
        // Synchronization prevents a concurrent Set-Cookie from replacing it between the
        // cookie removal and metadata cleanup.
        store.entries.removeIf { (key, cookie) ->
            cookie.expiresAt < now && store.remove(key, cookie).also { removed ->
                if (removed) persistent.remove(key)
            }
        }
        store.values.filter { it.matches(url) }
    }

    @Synchronized
    fun clear() {
        store.clear()
        persistent.clear()
        file.delete()
    }

    val size get() = store.size

    @Synchronized
    private fun save() {
        val array = JSONArray()
        store.forEach { (k, c) ->
            if (persistent[k] != true) return@forEach
            array.put(JSONObject().put("name", c.name).put("value", c.value).put("domain", c.domain).put("path", c.path)
                .put("expiresAt", c.expiresAt).put("secure", c.secure).put("httpOnly", c.httpOnly).put("hostOnly", c.hostOnly))
        }
        file.parentFile.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(array.toString())
        java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
}
