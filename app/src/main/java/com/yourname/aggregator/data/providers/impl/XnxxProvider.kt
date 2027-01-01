package com.yourname.aggregator.data.providers.impl

import com.yourname.aggregator.core.model.StreamSource
import com.yourname.aggregator.core.model.VideoItem
import com.yourname.aggregator.core.network.IframeStreamExtractor
import com.yourname.aggregator.core.network.NetworkClient
import com.yourname.aggregator.core.network.SafeFetch
import com.yourname.aggregator.data.providers.SiteProvider
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class XnxxProvider : SiteProvider {

    override val id: String = "xnxx"
    override val displayName: String = "XNXX"
    override val baseUrl: String = "https://www.xnxx.com"

    private val desktopHeaders = mapOf(
        "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
    )

    override suspend fun search(query: String, page: Int): List<VideoItem> {
        val cleanQuery = query.trim().lowercase()
        val encodedPlus = URLEncoder.encode(cleanQuery, StandardCharsets.UTF_8.toString())
        val encodedPath = encodedPlus.replace("+", "%20")
        val slug = cleanQuery.replace(Regex("""\s+"""), "-")
        val xnxxPage = (page - 1).coerceAtLeast(0)

        val candidates = if (page <= 1) {
            listOf(
                "$baseUrl/search/$encodedPlus",
                "$baseUrl/search/$encodedPath",
                "$baseUrl/search/$slug",
                "$baseUrl/search/$encodedPlus/0"
            )
        } else {
            listOf(
                "$baseUrl/search/$encodedPlus/$xnxxPage",
                "$baseUrl/search/$encodedPath/$xnxxPage",
                "$baseUrl/search/$slug/$xnxxPage",
                "$baseUrl/search/$encodedPlus/$page"
            )
        }

        return fetchFirstNonEmpty(candidates)
    }

    override suspend fun getTrending(page: Int): List<VideoItem> {
        val xnxxPage = (page - 1).coerceAtLeast(0)
        val candidates = if (page <= 1) {
            listOf(
                "$baseUrl/best",
                "$baseUrl/hits",
                "$baseUrl/"
            )
        } else {
            listOf(
                "$baseUrl/best/$xnxxPage",
                "$baseUrl/hits/$xnxxPage"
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
        val doc = SafeFetch.fetchDocument(
            url = videoPageUrl,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        val html = doc.html().replace("\\/", "/")

        val hlsUrl = Regex("""html5player\.setVideoHLS\(\s*['"](https?://[^'"]+)['"]\s*\)""")
            .find(html)?.groupValues?.get(1)
        val highUrl = Regex("""html5player\.setVideoUrlHigh\(\s*['"](https?://[^'"]+)['"]\s*\)""")
            .find(html)?.groupValues?.get(1)
        val lowUrl = Regex("""html5player\.setVideoUrlLow\(\s*['"](https?://[^'"]+)['"]\s*\)""")
            .find(html)?.groupValues?.get(1)

        val directUrl = listOfNotNull(hlsUrl, highUrl, lowUrl).firstOrNull { it.startsWith("http") }
        if (!directUrl.isNullOrBlank()) {
            return StreamSource.DirectStream(
                url = directUrl,
                headers = mapOf(
                    "Referer" to videoPageUrl,
                    "Origin" to baseUrl,
                    "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                )
            )
        }

        val extracted = IframeStreamExtractor.extractDirectStream(
            pageUrl = videoPageUrl,
            pageHtml = html,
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

        return StreamSource.WebFallback(videoPageUrl)
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$baseUrl$trimmed"
            else -> trimmed
        }
    }

    private fun extractThumbUrl(imgEl: Element?): String {
        if (imgEl == null) return ""
        val attrs = listOf("data-src", "data-original", "data-lazy-src", "src")
        for (attr in attrs) {
            val raw = imgEl.absUrl(attr).ifBlank { imgEl.attr(attr) }.trim()
            val normalized = normalizeUrl(raw)
            if (
                normalized.startsWith("http") &&
                !normalized.startsWith("data:") &&
                !normalized.contains("lightbox-blank", ignoreCase = true) &&
                !normalized.contains("blank.gif", ignoreCase = true)
            ) {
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

    private fun parseCards(doc: Document): List<VideoItem> {
        val results = mutableListOf<VideoItem>()
        val seen = HashSet<String>()

        // Pass 1: standard XNXX thumb-block cards
        for (card in doc.select("div.thumb-block")) {
            val linkEl = card.selectFirst("div.thumb-under p a[href*=/video-], div.thumb a[href*=/video-], a[href*=/video-]")
                ?: continue
            val pageUrl = normalizeUrl(linkEl.absUrl("href").ifBlank { linkEl.attr("href") })
                .substringBefore("#")
                .substringBefore("?")
            if (!pageUrl.contains("/video-") || !seen.add(pageUrl)) continue

            val imgEl = card.selectFirst("img")
            val thumb = extractThumbUrl(imgEl)
            if (thumb.isBlank()) continue

            val title = card.selectFirst("div.thumb-under p a")?.attr("title").orEmpty()
                .ifBlank { card.selectFirst("div.thumb-under p a")?.text().orEmpty() }
                .ifBlank { linkEl.attr("title") }
                .ifBlank { imgEl?.attr("alt").orEmpty() }
                .ifBlank {
                    pageUrl.substringAfterLast("/").replace("_", " ").replace("-", " ")
                }
                .trim()
            if (title.isBlank()) continue

            val durationText = card.selectFirst("p.metadata, span.duration")
                ?.text().orEmpty()
                .let { raw ->
                    Regex("""\b\d+\s*(?:min|sec|h)\b|\b\d{1,2}:\d{2}(?::\d{2})?\b""", RegexOption.IGNORE_CASE)
                        .find(raw)?.value.orEmpty()
                }

            val rawId = card.attr("data-id")
                .ifBlank { pageUrl.substringAfter("/video-").substringBefore("/") }
                .ifBlank { pageUrl.hashCode().toUInt().toString(16) }

            results.add(
                VideoItem(
                    id = "${id}_$rawId",
                    sourceId = id,
                    sourceName = displayName,
                    title = title,
                    pageUrl = pageUrl,
                    thumbnailUrl = thumb,
                    durationSeconds = parseXnxxDuration(durationText),
                    durationFormatted = durationText
                )
            )
        }

        // Pass 2: broad fallback
        if (results.isEmpty()) {
            for (linkEl in doc.select("a[href*=/video-]:has(img)")) {
                val pageUrl = normalizeUrl(linkEl.absUrl("href").ifBlank { linkEl.attr("href") })
                    .substringBefore("#")
                    .substringBefore("?")
                if (!seen.add(pageUrl)) continue

                val imgEl = linkEl.selectFirst("img")
                val thumb = extractThumbUrl(imgEl)
                if (thumb.isBlank()) continue

                val title = linkEl.attr("title")
                    .ifBlank { imgEl?.attr("alt").orEmpty() }
                    .ifBlank { linkEl.text() }
                    .ifBlank {
                        pageUrl.substringAfterLast("/").replace("_", " ").replace("-", " ")
                    }
                    .trim()
                if (title.isBlank()) continue

                val rawId = pageUrl.substringAfter("/video-").substringBefore("/")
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

    private fun parseXnxxDuration(raw: String): Int {
        val text = raw.trim().lowercase()
        if (text.isBlank()) return 0
        if (text.contains(":")) return SiteProvider.parseDurationToSeconds(text)

        val hours = Regex("""(\d+)\s*h""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val mins = Regex("""(\d+)\s*min""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val secs = Regex("""(\d+)\s*sec""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return (hours * 3600) + (mins * 60) + secs
    }
}
