package com.yourname.aggregator.data.providers.impl

import com.yourname.aggregator.core.model.StreamSource
import com.yourname.aggregator.core.model.VideoItem
import com.yourname.aggregator.core.network.IframeStreamExtractor
import com.yourname.aggregator.core.network.NetworkClient
import com.yourname.aggregator.core.network.SafeFetch
import com.yourname.aggregator.data.providers.SiteProvider
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class HentaiCityProvider : SiteProvider {

    override val id: String = "hentaicity"
    override val displayName: String = "HentaiCity"
    override val baseUrl: String = "https://www.hentaicity.com"

    private val desktopHeaders = mapOf(
        "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
    )

    override suspend fun search(query: String, page: Int): List<VideoItem> {
        val cleanQuery = query.trim()
        val slug = cleanQuery.replace(Regex("""\s+"""), "-").lowercase()
        val encodedSlug = URLEncoder.encode(slug, StandardCharsets.UTF_8.toString())

        val candidates = if (page <= 1) {
            listOf(
                "$baseUrl/search/video/$encodedSlug",
                "$baseUrl/search/video/${encodedSlug.replace("-", "+")}"
            )
        } else {
            listOf(
                "$baseUrl/search/video/$encodedSlug/$page",
                "$baseUrl/search/video/$encodedSlug?page=$page",
                "$baseUrl/search/video/$encodedSlug-$page.html"
            )
        }

        return fetchFirstNonEmpty(candidates)
    }

    override suspend fun getTrending(page: Int): List<VideoItem> {
        val candidates = if (page <= 1) {
            listOf(
                "$baseUrl/",
                "$baseUrl/videos/"
            )
        } else {
            listOf(
                "$baseUrl/videos/page/$page/",
                "$baseUrl/page/$page/"
            )
        }
        return fetchFirstNonEmpty(candidates)
    }

    private suspend fun fetchFirstNonEmpty(urls: List<String>): List<VideoItem> {
        var lastError: Throwable? = null
        for (url in urls) {
            val result = runCatching {
                val doc = SafeFetch.fetchDocument(
                    url = url,
                    referer = "$baseUrl/",
                    extraHeaders = desktopHeaders
                )
                parseCards(doc)
            }
            val items = result.getOrNull()
            if (!items.isNullOrEmpty()) return items
            if (result.isFailure) lastError = result.exceptionOrNull()
        }
        if (lastError != null) throw lastError
        return emptyList()
    }

    override suspend fun resolveStream(videoPageUrl: String): StreamSource {
        val cleanUrl = unwrapClickUrl(videoPageUrl)
        val doc = SafeFetch.fetchDocument(
            url = cleanUrl,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        val normalizedHtml = doc.html().replace("\\/", "/")

        val sourceTagUrls = doc.select("video source[src], video[src]")
            .mapNotNull { el ->
                val raw = el.absUrl("src").ifBlank { el.attr("src") }.trim()
                normalizeUrl(raw).takeIf { isCleanVideoUrl(it) }
            }

        val jsonLdUrls = Regex(
            """"contentUrl"\s*:\s*"(https?://[^"]+)"""",
            RegexOption.IGNORE_CASE
        ).findAll(normalizedHtml)
            .map { it.groupValues[1].trim() }
            .filter { isCleanVideoUrl(it) }
            .toList()

        val bestDirect = (sourceTagUrls + jsonLdUrls).distinct().firstOrNull()
        if (!bestDirect.isNullOrBlank()) {
            return StreamSource.DirectStream(
                url = bestDirect,
                headers = mapOf(
                    "Referer" to cleanUrl,
                    "Origin" to baseUrl,
                    "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                )
            )
        }

        val extracted = IframeStreamExtractor.extractDirectStream(
            pageUrl = cleanUrl,
            pageHtml = normalizedHtml,
            headers = desktopHeaders
        )
        if (extracted != null) {
            val (streamUrl, streamReferer) = extracted
            return StreamSource.DirectStream(
                url = streamUrl,
                headers = mapOf(
                    "Referer" to streamReferer,
                    "Origin" to baseUrl,
                    "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                )
            )
        }

        return StreamSource.WebFallback(cleanUrl)
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$baseUrl$trimmed"
            else -> trimmed
        }
    }

    private fun unwrapClickUrl(url: String): String {
        return url.replace(Regex("""/click/[^/]+/video/""", RegexOption.IGNORE_CASE), "/video/")
    }

    private fun extractThumbUrl(imgEl: Element?): String {
        if (imgEl == null) return ""
        val attrs = listOf(
            "data-original", "data-src", "data-lazy-src",
            "data-thumb", "data-webp", "src"
        )
        for (attr in attrs) {
            val raw = imgEl.absUrl(attr).ifBlank { imgEl.attr(attr) }.trim()
            val normalized = normalizeUrl(raw)
            if (normalized.startsWith("http") && !normalized.startsWith("data:")) {
                return normalized
            }
        }
        val srcset = imgEl.attr("srcset").trim()
        if (srcset.isNotBlank()) {
            val firstUrl = srcset.substringBefore(",").trim().substringBefore(" ")
            val normalized = normalizeUrl(firstUrl)
            if (normalized.startsWith("http")) return normalized
        }
        return ""
    }

    private fun isActualVideoPageUrl(url: String): Boolean {
        if (!url.startsWith("http")) return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase().orEmpty()
        if (!host.endsWith("hentaicity.com")) return false

        val path = uri.path?.lowercase().orEmpty()
        if (path.length < 4 || path == "/") return false

        val rejectedSegments = listOf(
            "/search", "/tag/", "/tags/", "/category/", "/categories/",
            "/model/", "/models/", "/pornstar/", "/channel/", "/channels/",
            "/studio/", "/page/", "/profile/", "/login", "/signup",
            "/register", "/contact", "/terms", "/privacy", "/dmca",
            "/straight/", "/gay/", "/shemale/", "/all-popular", "/most-popular"
        )
        if (rejectedSegments.any { path.contains(it) }) return false

        return path.startsWith("/video/") || path.endsWith(".html")
    }

    private fun isCleanVideoUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http")) return false
        val blocked = listOf("preview", "thumb", "sprite", "banner", "preroll", "vast", "promo")
        return blocked.none { lower.contains(it) }
    }

    private fun parseCards(doc: Document): List<VideoItem> {
        val results = mutableListOf<VideoItem>()
        val seen = HashSet<String>()

        // Pass 1: card containers
        val cards = doc.select("div.video-item, div.thumb-block, div.item, div.outer-item, article")
        for (card in cards) {
            val linkEl = card.select("a[href]")
                .firstOrNull { a ->
                    val url = unwrapClickUrl(
                        normalizeUrl(a.absUrl("href").ifBlank { a.attr("href") })
                            .substringBefore("#")
                    )
                    isActualVideoPageUrl(url)
                } ?: continue

            val pageUrl = unwrapClickUrl(
                normalizeUrl(linkEl.absUrl("href").ifBlank { linkEl.attr("href") })
                    .substringBefore("#")
                    .substringBefore("?")
            )
            if (!seen.add(pageUrl)) continue

            val imgEl = card.selectFirst("img")
            val thumb = extractThumbUrl(imgEl)
            if (thumb.isBlank()) continue

            val title = linkEl.attr("title")
                .ifBlank { card.selectFirst(".title, .video-title, h2, h3")?.text().orEmpty() }
                .ifBlank { imgEl?.attr("alt").orEmpty() }
                .ifBlank { linkEl.text() }
                .ifBlank {
                    pageUrl.substringAfterLast("/").substringBefore(".html").replace("-", " ")
                }
                .trim()
            if (title.isBlank()) continue

            val durationText = card.selectFirst(".time, .duration, span.length, .video-duration, .thumb-time")
                ?.text()?.trim().orEmpty()

            val rawId = pageUrl.substringAfterLast("/")
                .substringBefore(".html")
                .substringAfterLast("-")
                .ifBlank { pageUrl.hashCode().toUInt().toString(16) }

            results.add(
                VideoItem(
                    id = "${id}_$rawId",
                    sourceId = id,
                    sourceName = displayName,
                    title = title,
                    pageUrl = pageUrl,
                    thumbnailUrl = thumb,
                    durationSeconds = SiteProvider.parseDurationToSeconds(durationText),
                    durationFormatted = durationText
                )
            )
        }

        // Pass 2: broad fallback
        if (results.isEmpty()) {
            for (linkEl in doc.select("a[href]:has(img)")) {
                val pageUrl = unwrapClickUrl(
                    normalizeUrl(linkEl.absUrl("href").ifBlank { linkEl.attr("href") })
                        .substringBefore("#")
                        .substringBefore("?")
                )
                if (!isActualVideoPageUrl(pageUrl)) continue
                if (!seen.add(pageUrl)) continue

                val imgEl = linkEl.selectFirst("img")
                val thumb = extractThumbUrl(imgEl)
                if (thumb.isBlank()) continue

                val title = linkEl.attr("title")
                    .ifBlank { imgEl?.attr("alt").orEmpty() }
                    .ifBlank { linkEl.text() }
                    .ifBlank {
                        pageUrl.substringAfterLast("/").substringBefore(".html").replace("-", " ")
                    }
                    .trim()
                if (title.isBlank()) continue

                val rawId = pageUrl.substringAfterLast("/")
                    .substringBefore(".html")
                    .substringAfterLast("-")
                    .ifBlank { pageUrl.hashCode().toUInt().toString(16) }

                results.add(
                    VideoItem(
                        id = "${id}_$rawId",
                        sourceId = id,
                        sourceName = displayName,
                        title = title,
                        pageUrl = pageUrl,
                        thumbnailUrl = thumb
                    )
                )
            }
        }

        return results.distinctBy { it.id }
    }
}
