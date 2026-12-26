package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.AppDirs
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Request-level ad and tracker blocking for the embedded Chromium browser.
 *
 * EasyList/EasyPrivacy domain rules and the StevenBlack hosts list are cached locally.
 * This intentionally evaluates host rules only; cosmetic filters are applied separately
 * inside Chromium. Site-specific exceptions can be added without disabling the blocker.
 */
internal object BrowserAdBlock {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "browser-adblock-updater").apply { isDaemon = true }
    }
    private val cacheDir get() = File(AppDirs.data, "browser-adblock").apply { mkdirs() }
    private val blocked = AtomicReference(
        setOf(
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "adservice.google.com", "adnxs.com", "taboola.com", "outbrain.com",
            "popads.net", "popcash.net", "exoclick.com", "trafficjunky.net",
            "scorecardresearch.com", "quantserve.com", "adform.net", "adsrvr.org",
            "rubiconproject.com", "openx.net", "pubmatic.com", "criteo.com",
            "zedo.com", "lijit.com", "sharethrough.com", "smartadserver.com",
            "teads.tv", "adsterra.com", "propellerads.com"
        )
    )
    private val allowed = AtomicReference(emptySet<String>())

    private val sources = listOf(
        "https://big.oisd.nl/domainswild" to "oisd-big.txt",
        "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts" to "hosts.txt",
        "https://easylist.to/easylist/easylist.txt" to "easylist.txt",
        "https://easylist.to/easylist/easyprivacy.txt" to "easyprivacy.txt",
    )

    init {
        loadCached()
        refresh()
    }

    fun ruleCount(): Int = blocked.get().size

    fun shouldBlock(resourceUrl: String, initiatorUrl: String): Boolean {
        val domain = host(resourceUrl) ?: return false
        val initiator = host(initiatorUrl)
        if (initiator != null && (domain == initiator || domain.endsWith(".$initiator") || initiator.endsWith(".$domain"))) {
            return false
        }
        if (matches(domain, allowed.get())) return false
        return matches(domain, blocked.get())
    }

    private fun matches(host: String, rules: Set<String>): Boolean {
        var current = host
        while (current.isNotBlank()) {
            if (current in rules) return true
            val dot = current.indexOf('.')
            if (dot < 0) break
            current = current.substring(dot + 1)
        }
        return false
    }

    private fun host(value: String): String? =
        runCatching { URI(value).host?.lowercase()?.trimEnd('.') }.getOrNull()
            ?.takeIf { it.isNotBlank() }

    private fun loadCached() {
        val deny = linkedSetOf<String>()
        val allow = linkedSetOf<String>()
        sources.forEach { (_, fileName) ->
            File(cacheDir, fileName).takeIf { it.isFile }?.let { parse(it.readLines(), deny, allow) }
        }
        if (deny.isNotEmpty()) blocked.set(blocked.get() + deny)
        if (allow.isNotEmpty()) allowed.set(allow)
    }

    private fun refresh() {
        worker.execute {
            val deny = linkedSetOf<String>()
            val allow = linkedSetOf<String>()
            sources.forEach { (source, fileName) ->
                runCatching {
                    val connection = URL(source).openConnection() as HttpURLConnection
                    connection.connectTimeout = 7_000
                    connection.readTimeout = 12_000
                    connection.setRequestProperty("User-Agent", "RoarStream-AdBlock/1.0")
                    connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val lines = reader.readLines()
                        if (lines.isNotEmpty()) {
                            File(cacheDir, fileName).writeText(lines.joinToString("\n"))
                            parse(lines, deny, allow)
                        }
                    }
                    connection.disconnect()
                }
            }
            if (deny.isNotEmpty()) blocked.set(blocked.get() + deny)
            if (allow.isNotEmpty()) allowed.set(allow)
            System.err.println("I/browser-adblock: loaded ${blocked.get().size} blocked domains and ${allowed.get().size} exceptions")
        }
    }

    private fun parse(lines: List<String>, deny: MutableSet<String>, allow: MutableSet<String>) {
        val hostLine = Regex("""^(?:0\.0\.0\.0|127\.0\.0\.1|::1)\s+([^\s#]+)""")
        val networkRule = Regex("""^(@@)?\|\|([a-z0-9.-]+)\^(?:\$.*)?$""", RegexOption.IGNORE_CASE)
        val plainDomain = Regex("""^(?:\*\.)?([a-z0-9.-]+)$""", RegexOption.IGNORE_CASE)
        lines.forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("!") || line.startsWith("#")) return@forEach
            val hosts = hostLine.find(line)?.groupValues?.getOrNull(1)
            if (hosts != null && hosts.contains('.') && hosts != "localhost") {
                deny += hosts.lowercase()
                return@forEach
            }
            val rule = networkRule.matchEntire(line)
            val domain = rule?.groupValues?.getOrNull(2)
                ?: plainDomain.matchEntire(line)?.groupValues?.getOrNull(1)
                ?: return@forEach
            val normalized = domain.lowercase().trim('.')
            if (normalized.isBlank() || !normalized.contains('.') ||
                normalized.any { !(it.isLetterOrDigit() || it == '.' || it == '-') }) return@forEach
            if (rule?.groupValues?.getOrNull(1) == "@@") allow += normalized else deny += normalized
        }
    }
}
