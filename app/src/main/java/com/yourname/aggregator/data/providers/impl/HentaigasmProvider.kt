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

class HentaigasmProvider : SiteProvider {

    override val id: String = "hentaigasm"
    override val displayName: String = "Hentaigasm"
    override val baseUrl: String = "https://hentaigasm.com"

    private val desktopHeaders = mapOf(
        "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
    )

    override suspend fun search(query: String, page: Int): List<VideoItem> {
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.toString())
        val url = if (page <= 1) {
            "$baseUrl/?s=$encoded"
        } else {
            "$baseUrl/page/$page/?s=$encoded"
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
            "$baseUrl/?orderby=views"
        } else {
            "$baseUrl/page/$page/?orderby=views"
        }
        val doc = SafeFetch.fetchDocument(
            url = url,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        return parseCards(doc)
    }

    override suspend fun resolveStream(videoPageUrl: String): StreamSource {
        val html = SafeFetch.fetchText(
            url = videoPageUrl,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )

        val extracted = IframeStreamExtractor.extractDirectStream(
            pageUrl = videoPageUrl,
            pageHtml = html,
            headers = desktopHeaders
        )

        return if (extracted != null) {
            val (streamUrl, streamReferer) = extracted
            StreamSource.DirectStream(
                url = streamUrl,
                headers = mapOf(
                    "Referer" to streamReferer,
                    "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                )
            )
        } else {
            StreamSource.WebFallback(videoPageUrl)
        }
    }

    private fun parseCards(doc: Document): List<VideoItem> {
        val ignoredSegments = setOf(
            "/category/", "/tag/", "/genre/", "/page/", "/wp-",
            "/author/", "/feed", "/genres", "/newest", "/most-viewed"
        )
        val seenUrls = HashSet<String>()
        val results = mutableListOf<VideoItem>()

        val cards = doc.select("div.item-video, div.item, article, div.nag div.item")
        if (cards.isNotEmpty()) {
            for (card in cards) {
                val linkEl = card.selectFirst("a.clip-link, h2.entry-title a, h3 a, a[href]") ?: continue
                val pageUrl = linkEl.absUrl("href").substringBefore("#").substringBefore("?")
                if (!pageUrl.startsWith(baseUrl)) continue
                if (pageUrl.trimEnd('/') == baseUrl.trimEnd('/')) continue
                if (ignoredSegments.any { pageUrl.contains(it, ignoreCase = true) }) continue
                if (!seenUrls.add(pageUrl)) continue

                val imgEl = card.selectFirst("img")
                val thumb = listOf("data-src", "data-lazy-src", "data-original", "src")
                    .firstNotNullOfOrNull { attr ->
                        imgEl?.absUrl(attr)?.takeIf { it.startsWith("http") && !it.startsWith("data:") }
                    }.orEmpty()
                if (thumb.isBlank()) continue

                val title = linkEl.attr("title")
                    .ifBlank { card.selectFirst("h2.entry-title, h2, h3, .title")?.text().orEmpty() }
                    .ifBlank { imgEl?.attr("alt").orEmpty() }
                    .trim()
                if (title.isBlank()) continue

                val durationText = card.selectFirst(".time, .duration, span.overlay")?.text()?.trim().orEmpty()
                val tags = card.select("a[rel=tag], .entry-meta a[href*=/tag/], .entry-meta a[href*=/genre/]")
                    .map { it.text().trim() }
                    .filter { it.isNotEmpty() }

                results.add(
                    VideoItem(
                        id = "${id}_${pageUrl.hashCode().toUInt().toString(16)}",
                        sourceId = id,
                        sourceName = displayName,
                        title = title,
                        pageUrl = pageUrl,
                        thumbnailUrl = thumb,
                        durationSeconds = SiteProvider.parseDurationToSeconds(durationText),
                        durationFormatted = durationText,
                        tags = tags
                    )
                )
            }
        }

        // Broad fallback if theme wrapper classes differ
        if (results.isEmpty()) {
            for (link in doc.select("a:has(img)")) {
                val pageUrl = link.absUrl("href").substringBefore("#").substringBefore("?")
                if (!pageUrl.startsWith(baseUrl)) continue
                if (pageUrl.trimEnd('/') == baseUrl.trimEnd('/')) continue
                if (ignoredSegments.any { pageUrl.contains(it, ignoreCase = true) }) continue
                if (!seenUrls.add(pageUrl)) continue

                val imgEl = link.selectFirst("img")
                val thumb = listOf("data-src", "data-lazy-src", "data-original", "src")
                    .firstNotNullOfOrNull { attr ->
                        imgEl?.absUrl(attr)?.takeIf { it.startsWith("http") && !it.startsWith("data:") }
                    }.orEmpty()
                if (thumb.isBlank()) continue

                val title = link.attr("title")
                    .ifBlank { imgEl?.attr("alt").orEmpty() }
                    .trim()
                if (title.isBlank()) continue

                results.add(
                    VideoItem(
                        id = "${id}_${pageUrl.hashCode().toUInt().toString(16)}",
                        sourceId = id,
                        sourceName = displayName,
                        title = title,
                        pageUrl = pageUrl,
                        thumbnailUrl = thumb
                    )
                )
            }
        }

        return results
    }
}
