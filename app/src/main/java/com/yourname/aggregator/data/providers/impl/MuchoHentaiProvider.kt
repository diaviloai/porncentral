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

class MuchoHentaiProvider : SiteProvider {

    override val id: String = "muchohentai"
    override val displayName: String = "MuchoHentai"
    override val baseUrl: String = "https://muchohentai.com"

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
            extraHeaders = mapOf("User-Agent" to NetworkClient.DESKTOP_USER_AGENT)
        )
        return parseCards(doc)
    }

    override suspend fun getTrending(page: Int): List<VideoItem> {
        val url = if (page <= 1) {
            "$baseUrl/latest-hentai-posts"
        } else {
            "$baseUrl/latest-hentai-posts/page/$page"
        }
        val doc = SafeFetch.fetchDocument(
            url = url,
            referer = "$baseUrl/",
            extraHeaders = mapOf("User-Agent" to NetworkClient.DESKTOP_USER_AGENT)
        )
        return parseCards(doc)
    }

    override suspend fun resolveStream(videoPageUrl: String): StreamSource {
        val headers = mapOf("User-Agent" to NetworkClient.DESKTOP_USER_AGENT)
        val html = SafeFetch.fetchText(
            url = videoPageUrl,
            referer = "$baseUrl/",
            extraHeaders = headers
        )

        val extracted = IframeStreamExtractor.extractDirectStream(
            pageUrl = videoPageUrl,
            pageHtml = html,
            headers = headers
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
        val ignoredSegments = setOf("/series/", "/tag/", "/category/", "/page/", "/wp-", "/author/", "/feed")
        val seenUrls = HashSet<String>()
        val results = mutableListOf<VideoItem>()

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

            val cardRoot = link.parents().firstOrNull { parent ->
                parent.tagName() in setOf("article", "li") ||
                    parent.className().contains("post", ignoreCase = true)
            } ?: link.parent() ?: link

            val title = link.attr("title")
                .ifBlank { imgEl?.attr("alt").orEmpty() }
                .ifBlank { cardRoot.selectFirst("h2, h3, h4, .entry-title, .title")?.text().orEmpty() }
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

        return results
    }
}
