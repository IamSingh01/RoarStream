package com.lagradost.cloudstream3.linux.ui

import com.lagradost.cloudstream3.linux.AppDirs
import com.lagradost.cloudstream3.linux.Settings
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * ABP-style network filtering for the embedded Chromium browser.
 *
 * Supports host lists, ABP URL patterns/wildcards/separators, allow rules,
 * resource-type options, third-party rules and domain include/exclude options.
 * Unsupported/unknown options are ignored rather than turning a filter into a
 * false-positive block. Unsupported-option rules are skipped; standard cosmetic selectors are applied in Chromium.
 */
internal object BrowserAdBlock {
    private data class CosmeticRule(val domains: Set<String>, val excludedDomains: Set<String>, val selector: String, val exception: Boolean)

    private data class Rule(
        val pattern: Regex,
        val exception: Boolean,
        val types: Set<String>,
        val excludedTypes: Set<String>,
        val thirdParty: Boolean?,
        val includedDomains: Set<String>,
        val excludedDomains: Set<String>,
        val matchCase: Boolean,
    ) {
        fun matches(url: String, requestHost: String, initiatorHost: String?, resourceType: String): Boolean {
            if (types.isNotEmpty() && resourceType !in types) return false
            if (resourceType in excludedTypes) return false
            if (thirdParty != null && (isThirdParty(requestHost, initiatorHost) != thirdParty)) return false
            if (includedDomains.isNotEmpty() &&
                (initiatorHost == null || includedDomains.none { domainMatches(initiatorHost, it) })) return false
            if (excludedDomains.any { initiatorHost != null && domainMatches(initiatorHost, it) }) return false
            return pattern.containsMatchIn(url)
        }
    }

    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "browser-adblock-updater").apply { isDaemon = true }
    }
    private val cacheDir get() = File(AppDirs.data, "browser-adblock").apply { mkdirs() }
    private val builtInDomains = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adservice.google.com", "adnxs.com", "taboola.com", "outbrain.com",
        "popads.net", "popcash.net", "exoclick.com", "trafficjunky.net",
        "scorecardresearch.com", "quantserve.com", "adform.net", "adsrvr.org",
        "rubiconproject.com", "openx.net", "pubmatic.com", "criteo.com",
        "zedo.com", "lijit.com", "sharethrough.com", "smartadserver.com",
        "teads.tv", "adsterra.com", "propellerads.com"
    )
    private val blockedDomains = AtomicReference(builtInDomains)
    private val allowedDomains = AtomicReference(emptySet<String>())
    private val networkRules = AtomicReference<List<Rule>>(emptyList())
    private val exceptionRules = AtomicReference<List<Rule>>(emptyList())
    private val cosmeticRules = AtomicReference<List<CosmeticRule>>(emptyList())

    private val sources = listOf(
        "https://big.oisd.nl/domainswild" to "oisd-big.txt",
        "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts" to "hosts.txt",
        "https://easylist.to/easylist/easylist.txt" to "easylist.txt",
        "https://easylist.to/easylist/easyprivacy.txt" to "easyprivacy.txt",
        "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters.txt" to "ublock-filters.txt",
        "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/privacy.txt" to "ublock-privacy.txt",
        "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/badware.txt" to "ublock-badware.txt",
    )

    init {
        loadCached()
        refresh()
    }

    fun ruleCount(): Int = blockedDomains.get().size + networkRules.get().size

    fun cosmeticCssFor(pageUrl: String): String {
        if (!Settings.browserAdBlocking) return ""
        val pageHost = host(pageUrl) ?: return ""
        val rules = cosmeticRules.get()
        val exceptions = rules.filter { it.exception && (it.domains.isEmpty() || it.domains.any { d -> domainMatches(pageHost, d) }) }
            .map { it.selector }.toSet()
        return rules.asSequence().filter { !it.exception }
            .filter { it.domains.isEmpty() || it.domains.any { d -> domainMatches(pageHost, d) } }
            .filter { rule -> rule.excludedDomains.none { domainMatches(pageHost, it) } }
            .map { it.selector }.filter { it !in exceptions }
            .distinct().take(5000).joinToString(",")
    }

    /**
     * resourceType should be one of script, image, stylesheet, object,
     * xmlhttprequest, subdocument, media, font, websocket or other.
     */
    fun shouldBlock(resourceUrl: String, initiatorUrl: String, resourceType: String = "other"): Boolean {
        if (!Settings.browserAdBlocking) return false
        val requestHost = host(resourceUrl) ?: return false
        val initiatorHost = host(initiatorUrl)
        val type = resourceType.lowercase()
        val isDomainBlocked = matchesDomain(requestHost, blockedDomains.get()) &&
            !matchesDomain(requestHost, allowedDomains.get())
        val url = resourceUrl
        val exceptions = exceptionRules.get()
        if (exceptions.any { it.matches(url, requestHost, initiatorHost, type) }) return false
        if (isDomainBlocked) return true
        return networkRules.get().any { it.matches(url, requestHost, initiatorHost, type) }
    }

    private fun matchesDomain(host: String, rules: Set<String>): Boolean {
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

    private fun domainMatches(host: String, domain: String): Boolean =
        host == domain || host.endsWith(".$domain")

    // A conservative registrable-domain approximation; exact PSL matching is not
    // needed for blocking most trackers, but avoids treating subdomains as third-party.
    fun isThirdPartyRequest(requestUrl: String, initiatorUrl: String): Boolean {
        val requestHost = host(requestUrl) ?: return false
        val initiatorHost = host(initiatorUrl) ?: return false
        return isThirdParty(requestHost, initiatorHost)
    }

    private fun isThirdParty(requestHost: String, initiatorHost: String?): Boolean {
        if (initiatorHost == null) return true
        return registrable(requestHost) != registrable(initiatorHost)
    }

    private val multiLabelPublicSuffixes = setOf(
        "co.uk", "org.uk", "gov.uk", "ac.uk", "com.au", "net.au", "org.au", "edu.au",
        "gov.au", "co.nz", "net.nz", "org.nz", "com.br", "com.cn", "net.cn", "org.cn",
        "com.sg", "com.hk", "com.my", "com.ph", "com.tw", "co.in", "firm.in", "net.in",
        "org.in", "gen.in", "ind.in", "co.jp", "ne.jp", "or.jp", "com.mx", "com.tr",
        "com.ar", "com.pl", "com.ua", "com.ru", "co.za", "com.ng", "com.pk", "com.bd",
        "com.vn", "com.eg", "com.sa", "com.ae", "com.co", "com.pe", "com.ve"
    )

    private fun registrable(host: String): String {
        val labels = host.split('.')
        if (labels.size <= 2) return host
        val suffix = labels.takeLast(2).joinToString(".")
        return if (suffix in multiLabelPublicSuffixes) labels.takeLast(3).joinToString(".") else suffix
    }

    private fun loadCached() {
        val domains = linkedSetOf<String>()
        val allowed = linkedSetOf<String>()
        val rules = linkedMapOf<String, Rule>()
        val exceptions = linkedMapOf<String, Rule>()
        val cosmetics = linkedMapOf<String, CosmeticRule>()
        sources.forEach { (_, fileName) ->
            File(cacheDir, fileName).takeIf { it.isFile }?.let {
                parse(it.readLines(), domains, allowed, rules, exceptions, cosmetics)
            }
        }
        blockedDomains.set(builtInDomains + domains)
        allowedDomains.set(allowed)
        networkRules.set(rules.values.toList())
        exceptionRules.set(exceptions.values.toList())
        cosmeticRules.set(cosmetics.values.toList())
    }

    private fun refresh() {
        worker.execute {
            val domains = linkedSetOf<String>()
            val allowed = linkedSetOf<String>()
            val rules = linkedMapOf<String, Rule>()
            val exceptions = linkedMapOf<String, Rule>()
            val cosmetics = linkedMapOf<String, CosmeticRule>()
            sources.forEach { (source, fileName) ->
                runCatching {
                    val connection = URL(source).openConnection() as HttpURLConnection
                    connection.connectTimeout = 7_000
                    connection.readTimeout = 20_000
                    connection.setRequestProperty("User-Agent", "RoarStream-AdBlock/2.0")
                    connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val lines = reader.readLines()
                        if (lines.isNotEmpty()) {
                            File(cacheDir, fileName).writeText(lines.joinToString("\n"))
                            parse(lines, domains, allowed, rules, exceptions, cosmetics)
                        }
                    }
                    connection.disconnect()
                }.onFailure { System.err.println("W/browser-adblock: couldn't refresh $source: ${it.message}") }
            }
            if (domains.isNotEmpty() || rules.isNotEmpty() || exceptions.isNotEmpty()) {
                blockedDomains.set(builtInDomains + domains)
                allowedDomains.set(allowed)
                networkRules.set(rules.values.toList())
                exceptionRules.set(exceptions.values.toList())
                cosmeticRules.set(cosmetics.values.toList())
                System.err.println("I/browser-adblock: loaded ${ruleCount()} network/domain rules and ${allowed.size} domain exceptions")
            }
        }
    }

    private fun parse(
        lines: List<String>,
        domains: MutableSet<String>,
        allowed: MutableSet<String>,
        rules: MutableMap<String, Rule>,
        exceptions: MutableMap<String, Rule>,
        cosmetics: MutableMap<String, CosmeticRule>,
    ) {
        val hostsLine = Regex("""^(?:0\.0\.0\.0|127\.0\.0\.1|::1)\s+([^\s#]+)""")
        lines.forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("!") ||
                (line.startsWith("#") && !line.startsWith("##") && !line.startsWith("#@#")) ||
                line.startsWith("[") || line.startsWith("@@?")) return@forEach

            val cosmetic = parseCosmeticRule(line)
            if (cosmetic != null) {
                cosmetics[line] = cosmetic
                return@forEach
            }

            val mappedHost = hostsLine.find(line)?.groupValues?.getOrNull(1)
            if (mappedHost != null && mappedHost.contains('.') && mappedHost != "localhost") {
                domains += mappedHost.lowercase()
                return@forEach
            }

            // OISD domainswild format and plain hosts allow-list input.
            if (!line.contains('/') && !line.contains('$') && !line.contains('*') &&
                !line.contains('^') && !line.startsWith("@@")) {
                val plain = line.removePrefix("||").removePrefix("*.").trim('.').lowercase()
                if (plain.matches(Regex("""[a-z0-9.-]+""")) && plain.contains('.')) {
                    domains += plain
                    return@forEach
                }
            }

            val parsed = parseNetworkRule(line) ?: return@forEach
            val key = line
            if (parsed.exception) exceptions[key] = parsed else rules[key] = parsed
        }
    }

    private fun parseCosmeticRule(line: String): CosmeticRule? {
        // Extended CSS/scriptlet filters are deliberately excluded; only standard CSS
        // selectors are injected into Chromium.
        if (line.contains("#?#") || line.contains("#$#") || line.contains("#%#")) return null
        val exceptionIndex = line.indexOf("#@#")
        val normalIndex = line.indexOf("##")
        val isException = exceptionIndex >= 0 && (normalIndex < 0 || exceptionIndex <= normalIndex)
        val index = if (isException) exceptionIndex else normalIndex
        if (index < 0) return null
        val domainPart = line.substring(0, index)
        val selector = line.substring(index + if (isException) 3 else 2).trim()
        if (selector.isBlank() || selector.length > 500 || selector.contains("{") || selector.contains("}")) return null
        val included = linkedSetOf<String>()
        val excluded = linkedSetOf<String>()
        if (domainPart.isNotBlank()) domainPart.split(',').forEach {
            val value = it.trim().lowercase().removePrefix("www.")
            if (value.startsWith("~")) excluded += value.drop(1)
            else if (value.isNotBlank() && value.matches(Regex("[a-z0-9.-]+"))) included += value
        }
        return CosmeticRule(included, excluded, selector, isException)
    }

    private fun parseNetworkRule(line: String): Rule? {
        val exception = line.startsWith("@@")
        var body = if (exception) line.removePrefix("@@") else line
        val optionIndex = body.lastIndexOf('$')
        val optionText = if (optionIndex >= 0) body.substring(optionIndex + 1) else ""
        if (optionIndex >= 0) body = body.substring(0, optionIndex)
        if (body.isBlank() || body.startsWith("!") || body.startsWith("#")) return null

        val types = linkedSetOf<String>()
        val excludedTypes = linkedSetOf<String>()
        var thirdParty: Boolean? = null
        val includedDomains = linkedSetOf<String>()
        val excludedDomains = linkedSetOf<String>()
        var matchCase = false
        var unsupportedOption = false
        val supportedTypes = setOf(
            "script", "image", "stylesheet", "object", "xmlhttprequest",
            "subdocument", "document", "media", "font", "websocket", "ping", "other"
        )
        optionText.split(',').filter { it.isNotBlank() }.forEach { rawOption ->
            val option = rawOption.trim()
            when {
                option.equals("third-party", true) -> thirdParty = true
                option.equals("~third-party", true) -> thirdParty = false
                option.equals("match-case", true) -> matchCase = true
                option.startsWith("domain=", true) -> option.substringAfter('=').split('|').forEach {
                    val value = it.trim().lowercase()
                    if (value.startsWith('~')) excludedDomains += value.drop(1) else if (value.isNotBlank()) includedDomains += value
                }
                option.startsWith("~") && option.drop(1).lowercase() in supportedTypes ->
                    excludedTypes += option.drop(1).lowercase()
                option.lowercase() in supportedTypes -> types += option.lowercase()
                else -> unsupportedOption = true
            }
        }
        if (unsupportedOption) return null
        val regex = compilePattern(body, matchCase) ?: return null
        return Rule(regex, exception, types, excludedTypes, thirdParty, includedDomains, excludedDomains, matchCase)
    }

    private fun compilePattern(pattern: String, matchCase: Boolean): Regex? {
        val options = if (matchCase) emptySet() else setOf(RegexOption.IGNORE_CASE)
        if (pattern.length >= 2 && pattern.startsWith("/") && pattern.endsWith("/")) {
            return runCatching { Regex(pattern.substring(1, pattern.length - 1), options) }.getOrNull()
        }
        val out = StringBuilder()
        var i = 0
        while (i < pattern.length) {
            when {
                pattern.startsWith("||", i) -> {
                    out.append("^(?:https?:)?//(?:[^/]+\\.)?")
                    i += 2
                }
                pattern[i] == '|' -> {
                    out.append(if (i == 0) "^" else "$")
                    i++
                }
                pattern[i] == '*' -> {
                    out.append(".*")
                    i++
                }
                pattern[i] == '^' -> {
                    out.append("(?:[^a-zA-Z0-9_.%-]|$)")
                    i++
                }
                else -> {
                    out.append(Regex.escape(pattern[i].toString()))
                    i++
                }
            }
        }
        return runCatching {
            Regex(out.toString(), options)
        }.getOrNull()
    }
}
