package com.yourname.aggregator.core.network

import android.util.Base64
import org.jsoup.Jsoup
import java.net.URI

object IframeStreamExtractor {

    private val AD_OR_PREVIEW_KEYWORDS = listOf(
        "preview", "thumb", "sprite", "banner", "preroll", "pre-roll",
        "vast", "promo", "commercial", "outstream", "adserver", "intro_ad",
        "doubleclick", "exoclick", "trafficjunky", "juicyads", "popads"
    )

    private val IGNORED_IFRAME_HOSTS = listOf(
        "google.com", "googletagmanager.com", "doubleclick.net", "facebook.com",
        "twitter.com", "x.com", "discord.com", "chatango.com", "cackle.me",
        "vuukle.com", "exoclick.com", "trafficjunky.net", "juicyads.com",
        "adsterra.com", "popads.net", "propellerads.com", "tsyndicate.com"
    )

    /**
     * Scans [pageHtml] for direct stream URLs first, then follows any embedded
     * player <iframe> elements up to [maxDepth] levels deep to extract the real
     * .m3u8 or .mp4 video stream.
     */
    suspend fun extractDirectStream(
        pageUrl: String,
        pageHtml: String,
        headers: Map<String, String>,
        maxDepth: Int = 2
    ): Pair<String, String>? {
        findBestStreamInHtml(pageHtml)?.let { streamUrl ->
            return streamUrl to pageUrl
        }

        if (maxDepth <= 0) return null

        val iframeUrls = extractCandidateIframes(pageUrl, pageHtml)
        for (iframeUrl in iframeUrls.take(4)) {
            val iframeHtml = runCatching {
                SafeFetch.fetchText(
                    url = iframeUrl,
                    referer = pageUrl,
                    extraHeaders = headers
                )
            }.getOrNull() ?: continue

            val unpackedHtml = unpackDeanEdwardsIfPresent(iframeHtml)
            findBestStreamInHtml(unpackedHtml)?.let { streamUrl ->
                return streamUrl to iframeUrl
            }

            if (maxDepth > 1) {
                extractDirectStream(
                    pageUrl = iframeUrl,
                    pageHtml = unpackedHtml,
                    headers = headers,
                    maxDepth = maxDepth - 1
                )?.let { nested ->
                    return nested
                }
            }
        }

        return null
    }

    fun findBestStreamInHtml(rawHtml: String): String? {
        val normalized = rawHtml.replace("\\/", "/")

        val quotedSourceRegex = Regex(
            """(?:file|src|source|video_url|videoUrl|hls|mp4|url)\s*[:=]\s*['"](https?://[^'"\s<>]+\.(?:m3u8|mp4)(?:\?[^'"\s<>]*)?)['"]""",
            RegexOption.IGNORE_CASE
        )
        val genericStreamRegex = Regex(
            """(https?://[^'"\s\\<>]+\.(?:m3u8|mp4)(?:\?[^'"\s\\<>]*)?)""",
            RegexOption.IGNORE_CASE
        )

        val candidates = (
            quotedSourceRegex.findAll(normalized).map { it.groupValues[1] } +
                genericStreamRegex.findAll(normalized).map { it.groupValues[1] }
            )
            .map { it.trim() }
            .filter { isCleanStreamCandidate(it) }
            .distinct()
            .toList()

        return candidates.firstOrNull { it.substringBefore("?").endsWith(".m3u8", ignoreCase = true) }
            ?: candidates.firstOrNull { it.contains("1080") || it.contains("720") }
            ?: candidates.firstOrNull()
    }

    private fun extractCandidateIframes(basePageUrl: String, html: String): List<String> {
        val doc = Jsoup.parse(html, basePageUrl)
        val urls = LinkedHashSet<String>()

        for (iframe in doc.select("iframe")) {
            val rawSrc = listOf("src", "data-src", "data-lazy-src", "data-litespeed-src")
                .firstNotNullOfOrNull { attr ->
                    iframe.absUrl(attr).takeIf { it.startsWith("http") }
                        ?: iframe.attr(attr).takeIf { it.startsWith("//") }?.let { "https:$it" }
                } ?: continue

            if (isAllowedPlayerHost(rawSrc)) {
                urls.add(rawSrc)
            }
        }

        // Decode base64-encoded iframe tags (e.g. atob("PGlmcmFtZSBzcmM9..."))
        val base64Regex = Regex("""atob\(\s*['"]([A-Za-z0-9+/=]{24,})['"]\s*\)""")
        for (match in base64Regex.findAll(html)) {
            val decoded = runCatching {
                String(Base64.decode(match.groupValues[1], Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull().orEmpty()

            if (decoded.contains("<iframe", ignoreCase = true)) {
                val innerDoc = Jsoup.parse(decoded, basePageUrl)
                innerDoc.select("iframe").forEach { iframe ->
                    val src = iframe.absUrl("src").ifBlank { iframe.attr("src") }
                    if (src.startsWith("http") && isAllowedPlayerHost(src)) {
                        urls.add(src)
                    }
                }
            }
        }

        return urls.toList()
    }

    private fun isAllowedPlayerHost(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")
        if (host.isBlank()) return false
        return IGNORED_IFRAME_HOSTS.none { blocked ->
            host == blocked || host.endsWith(".$blocked")
        }
    }

    private fun isCleanStreamCandidate(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http")) return false
        return AD_OR_PREVIEW_KEYWORDS.none { keyword -> lower.contains(keyword) }
    }

    /**
     * Unpacks standard Dean Edwards p,a,c,k,e,d JavaScript blocks commonly used
     * by anime/hentai embed hosts to hide JWPlayer / Plyr source URLs.
     */
    private fun unpackDeanEdwardsIfPresent(html: String): String {
        val packerRegex = Regex(
            """eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('(.*?)',\s*(\d+),\s*(\d+),\s*'([^']+)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL
        )
        val match = packerRegex.find(html) ?: return html

        return runCatching {
            val payload = match.groupValues[1]
                .replace("\\'", "'")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
            val radix = match.groupValues[2].toInt()
            val count = match.groupValues[3].toInt()
            val symtab = match.groupValues[4].split("|")

            val unpacked = Regex("""\b\w+\b""").replace(payload) { tokenMatch ->
                val word = tokenMatch.value
                val index = word.toIntOrNull(radix)
                if (index != null && index in 0 until count && index < symtab.size && symtab[index].isNotEmpty()) {
                    symtab[index]
                } else {
                    word
                }
            }
            html + "\n" + unpacked
        }.getOrDefault(html)
    }
}
