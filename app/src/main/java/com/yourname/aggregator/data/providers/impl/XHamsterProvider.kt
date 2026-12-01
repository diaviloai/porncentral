package com.yourname.aggregator.data.providers.impl

import com.yourname.aggregator.core.model.StreamSource
import com.yourname.aggregator.core.model.VideoItem
import com.yourname.aggregator.core.network.NetworkClient
import com.yourname.aggregator.core.network.SafeFetch
import com.yourname.aggregator.data.providers.SiteProvider
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class XHamsterProvider : SiteProvider {

    override val id: String = "xhamster"
    override val displayName: String = "xHamster"
    override val baseUrl: String = "https://xhamster.com"

    private val desktopHeaders = mapOf(
        "User-Agent" to NetworkClient.DESKTOP_USER_AGENT,
        "Cookie" to "age_verified=1"
    )

    override suspend fun search(query: String, page: Int): List<VideoItem> {
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.toString())
        val url = "$baseUrl/search/$encoded?page=$page"
        val doc = SafeFetch.fetchDocument(
            url = url,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        return parseCards(doc)
    }

    override suspend fun getTrending(page: Int): List<VideoItem> {
        val url = if (page <= 1) "$baseUrl/" else "$baseUrl/$page"
        val doc = SafeFetch.fetchDocument(
            url = url,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        return parseCards(doc)
    }

    override suspend fun resolveStream(videoPageUrl: String): StreamSource {
        val desktopUrl = videoPageUrl.replace("://m.xhamster.com", "://xhamster.com")
        val html = SafeFetch.fetchText(
            url = desktopUrl,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )

        val qualityRegex = Regex(""""(?:720p|480p|1080p|240p|url|fallback)"\s*:\s*"(https?:\\?/\\?/[^"]+\.(?:m3u8|mp4)[^"]*)"""")
        val genericRegex = Regex("""(https?:\\?/\\?/[^"'\s\\<>]+\.(?:m3u8|mp4)(?:\?[^"'\s\\<>]*)?)""")

        val candidates = (
            qualityRegex.findAll(html).map { it.groupValues[1].replace("\\/", "/") } +
                genericRegex.findAll(html).map { it.groupValues[1].replace("\\/", "/") }
            ).filter { url ->
            url.startsWith("http") &&
                !url.contains("preview", ignoreCase = true) &&
                !url.contains("thumb", ignoreCase = true)
        }.toList()

        val bestUrl = candidates.firstOrNull { it.contains(".m3u8") || it.contains("720p") }
            ?: candidates.firstOrNull()

        return if (!bestUrl.isNullOrBlank()) {
            StreamSource.DirectStream(
                url = bestUrl,
                headers = mapOf(
                    "Referer" to desktopUrl,
                    "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                )
            )
        } else {
            StreamSource.WebFallback(desktopUrl)
        }
    }

    private fun parseCards(doc: Document): List<VideoItem> {
        val links = doc.select("a[href*=/videos/]")
        val seenUrls = HashSet<String>()
        val results = mutableListOf<VideoItem>()

        for (link in links) {
            val pageUrl = link.absUrl("href").substringBefore("#").substringBefore("?")
            if (pageUrl.isBlank() || !seenUrls.add(pageUrl)) continue

            val card = link.parents().firstOrNull { parent ->
                parent.attr("data-video-id").isNotBlank() ||
                    parent.className().contains("thumb", ignoreCase = true)
            } ?: link.parent() ?: link

            val imgEl = card.selectFirst("img")
            val thumb = listOf("data-src", "src")
                .firstNotNullOfOrNull { attr ->
                    imgEl?.absUrl(attr)?.takeIf { it.startsWith("http") }
                }.orEmpty()

            val title = card.selectFirst("a.video-thumb-info__name, [class*=info__name]")?.text()
                .orEmpty()
                .ifBlank { link.attr("title") }
                .ifBlank { imgEl?.attr("alt").orEmpty() }
                .ifBlank { link.text() }
                .trim()

            if (title.isBlank() || thumb.isBlank()) continue

            val durationText = card.selectFirst("[class*=duration], time")?.text()?.trim().orEmpty()
            val rawId = card.attr("data-video-id")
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

        return results
    }
}
