package com.yourname.aggregator.data.providers.impl

import com.yourname.aggregator.core.model.StreamSource
import com.yourname.aggregator.core.model.VideoItem
import com.yourname.aggregator.core.network.IframeStreamExtractor
import com.yourname.aggregator.core.network.NetworkClient
import com.yourname.aggregator.core.network.SafeFetch
import com.yourname.aggregator.data.providers.SiteProvider
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class PornhatProvider : SiteProvider {

    override val id: String = "pornhat"
    override val displayName: String = "PornHat"
    override val baseUrl: String = "https://www.pornhat.com"

    private val desktopHeaders = mapOf(
        "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
    )

    override suspend fun search(query: String, page: Int): List<VideoItem> {
        val slugQuery = query.trim().replace(Regex("""\s+"""), "-")
        val encoded = URLEncoder.encode(slugQuery, StandardCharsets.UTF_8.toString())
        val url = if (page <= 1) {
            "$baseUrl/search/$encoded/"
        } else {
            "$baseUrl/search/$encoded/$page/"
        }
        val doc = SafeFetch.fetchDocument(
            url = url,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        return parseCards(doc)
    }

    override suspend fun getTrending(page: Int): List<VideoItem> {
        val url = if (page <= 1) {
            "$baseUrl/most-popular/"
        } else {
            "$baseUrl/most-popular/$page/"
        }
        val doc = SafeFetch.fetchDocument(
            url = url,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        return parseCards(doc)
    }

    override suspend fun resolveStream(videoPageUrl: String): StreamSource {
        val doc = SafeFetch.fetchDocument(
            url = videoPageUrl,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        val rawHtml = doc.html()
        val normalizedHtml = rawHtml.replace("\\/", "/")

        // 1. Direct <video><source src="..."> tags (highest reliability)
        val sourceTagUrls = doc.select("video source[src], video[src]")
            .mapNotNull { el ->
                val src = el.absUrl("src").ifBlank { el.attr("src") }.trim()
                src.takeIf { isCleanVideoUrl(it) }
            }

        // 2. KVS flashvars: video_alt_url2 (1080p), video_alt_url (720p), video_url (480p/default)
        val kvsRegex = Regex(
            """video_(?:alt_)?url\d*\s*[:=]\s*['"](https?://[^'"]+)['"]""",
            RegexOption.IGNORE_CASE
        )
        val kvsUrls = kvsRegex.findAll(normalizedHtml)
            .map { it.groupValues[1].trim() }
            .filter { isCleanVideoUrl(it) }
            .toList()

        // 3. Direct download links
        val downloadUrls = doc.select("a.tag_item_download[href], a[href*=get_file], a[href*=download=true]")
            .mapNotNull { el ->
                val href = el.absUrl("href").trim()
                href.takeIf { isCleanVideoUrl(it) }
            }

        val combined = (sourceTagUrls + kvsUrls + downloadUrls).distinct()
        val bestDirect = combined.firstOrNull { it.substringBefore("?").endsWith(".m3u8", ignoreCase = true) }
            ?: combined.firstOrNull { it.contains("1080") }
            ?: combined.firstOrNull { it.contains("720") }
            ?: combined.firstOrNull()

        if (!bestDirect.isNullOrBlank()) {
            return StreamSource.DirectStream(
                url = bestDirect,
                headers = mapOf(
                    "Referer" to videoPageUrl,
                    "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                )
            )
        }

        // 4. Fallback: scan embedded player iframes
        val extracted = IframeStreamExtractor.extractDirectStream(
            pageUrl = videoPageUrl,
            pageHtml = normalizedHtml,
            headers = desktopHeaders
        )
        if (extracted != null) {
            val (streamUrl, streamReferer) = extracted
            return StreamSource.DirectStream(
                url = streamUrl,
                headers = mapOf(
                    "Referer" to streamReferer,
                    "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                )
            )
        }

        return StreamSource.WebFallback(videoPageUrl)
    }

    private fun isCleanVideoUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http")) return false
        if (lower.startsWith("function/")) return false
        val blocked = listOf(
            "preview", "thumb", "sprite", "banner", "preroll", "pre-roll",
            "vast", "promo", "commercial", "outstream", "adserver",
            "exoclick", "magsrv", "realsrv", "tsyndicate", "juicyads", "trafficjunky"
        )
        return blocked.none { lower.contains(it) }
    }

    private fun parseCards(doc: Document): List<VideoItem> {
        val cards = doc.select("div.item, div.thumb")
        val results = mutableListOf<VideoItem>()

        for (card in cards) {
            val linkEl = card.selectFirst("a[href*=/video/], a.th") ?: continue
            val pageUrl = linkEl.absUrl("href").substringBefore("#")
            if (pageUrl.isBlank() || !pageUrl.contains("/video/")) continue

            val imgEl = card.selectFirst("img")
            val title = linkEl.attr("title")
                .ifBlank { card.selectFirst("strong.title, .title, h2, h3")?.text().orEmpty() }
                .ifBlank { imgEl?.attr("alt").orEmpty() }
                .trim()
            if (title.isBlank()) continue

            val thumb = listOf("data-original", "data-src", "src")
                .firstNotNullOfOrNull { attr ->
                    imgEl?.absUrl(attr)?.takeIf { it.startsWith("http") && !it.startsWith("data:") }
                }.orEmpty()

            val preview = imgEl?.attr("data-preview")?.takeIf { it.startsWith("http") }
            val durationText = card.selectFirst("div.duration, .duration, span.time")?.text()?.trim().orEmpty()
            val rawId = card.attr("data-id")
                .ifBlank {
                    pageUrl.substringAfter("/video/", "").substringBefore("/")
                }
                .ifBlank { pageUrl.hashCode().toUInt().toString(16) }

            results.add(
                VideoItem(
                    id = "${id}_$rawId",
                    sourceId = id,
                    sourceName = displayName,
                    title = title,
                    pageUrl = pageUrl,
                    thumbnailUrl = thumb,
                    previewVideoUrl = preview,
                    durationSeconds = SiteProvider.parseDurationToSeconds(durationText),
                    durationFormatted = durationText
                )
            )
        }

        return results.distinctBy { it.id }
    }
}
