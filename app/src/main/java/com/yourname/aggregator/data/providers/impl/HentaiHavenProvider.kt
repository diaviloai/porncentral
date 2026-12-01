package com.yourname.aggregator.data.providers.impl

import com.yourname.aggregator.core.model.StreamSource
import com.yourname.aggregator.core.model.VideoItem
import com.yourname.aggregator.core.network.NetworkClient
import com.yourname.aggregator.core.network.SafeFetch
import com.yourname.aggregator.data.providers.SiteProvider
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class HentaiHavenProvider : SiteProvider {

    override val id: String = "hentaihaven"
    override val displayName: String = "HentaiHaven"
    override val baseUrl: String = "https://hentaihaven.xxx"

    override suspend fun search(query: String, page: Int): List<VideoItem> {
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.toString())
        val url = if (page <= 1) {
            "$baseUrl/?s=$encoded&post_type=wp-manga"
        } else {
            "$baseUrl/page/$page/?s=$encoded&post_type=wp-manga"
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
            "$baseUrl/watch/?m_orderby=views"
        } else {
            "$baseUrl/watch/page/$page/?m_orderby=views"
        }
        val doc = SafeFetch.fetchDocument(
            url = url,
            referer = "$baseUrl/",
            extraHeaders = mapOf("User-Agent" to NetworkClient.DESKTOP_USER_AGENT)
        )
        return parseCards(doc)
    }

    override suspend fun resolveStream(videoPageUrl: String): StreamSource {
        val html = SafeFetch.fetchText(
            url = videoPageUrl,
            referer = "$baseUrl/",
            extraHeaders = mapOf("User-Agent" to NetworkClient.DESKTOP_USER_AGENT)
        )

        val streamRegex = Regex("""(https?:\\?/\\?/[^"'\s\\<>]+\.(?:m3u8|mp4)(?:\?[^"'\s\\<>]*)?)""")
        val streamUrl = streamRegex.findAll(html)
            .map { it.groupValues[1].replace("\\/", "/") }
            .firstOrNull { !it.contains("preview", ignoreCase = true) }

        return if (!streamUrl.isNullOrBlank()) {
            StreamSource.DirectStream(
                url = streamUrl,
                headers = mapOf(
                    "Referer" to videoPageUrl,
                    "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                )
            )
        } else {
            StreamSource.WebFallback(videoPageUrl)
        }
    }

    private fun parseCards(doc: Document): List<VideoItem> {
        val cards = doc.select("div.page-item-detail, div.c-tabs-item__content, div.video-item")
        val results = mutableListOf<VideoItem>()

        for (card in cards) {
            val linkEl = card.selectFirst("div.item-thumb a, div.tab-thumb a, h3 a, h4 a, a[href*=/watch/]")
                ?: continue
            val pageUrl = linkEl.absUrl("href").substringBefore("#")
            if (pageUrl.isBlank()) continue

            val imgEl = card.selectFirst("img")
            val title = card.selectFirst("h3 a, h4 a, div.post-title a")?.text()?.trim()
                .orEmpty()
                .ifBlank { linkEl.attr("title").ifBlank { imgEl?.attr("alt").orEmpty() }.trim() }
            if (title.isBlank()) continue

            val thumb = listOf("data-src", "data-lazy-src", "data-original", "src")
                .firstNotNullOfOrNull { attr ->
                    imgEl?.absUrl(attr)?.takeIf { it.startsWith("http") && !it.startsWith("data:") }
                }.orEmpty()

            val tags = card.select("div.mg_genres a, div.genres-content a")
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
                    tags = tags
                )
            )
        }

        return results.distinctBy { it.pageUrl }
    }
}
