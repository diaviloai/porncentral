package com.yourname.aggregator.data.providers.impl

import com.yourname.aggregator.core.model.StreamSource
import com.yourname.aggregator.core.model.VideoItem
import com.yourname.aggregator.core.network.NetworkClient
import com.yourname.aggregator.core.network.SafeFetch
import com.yourname.aggregator.data.providers.SiteProvider
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class Rule34VideoProvider : SiteProvider {

    override val id: String = "rule34video"
    override val displayName: String = "Rule34Video"
    override val baseUrl: String = "https://rule34video.com"

    private val desktopHeaders = mapOf(
        "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
    )

    override suspend fun search(query: String, page: Int): List<VideoItem> {
        val slugQuery = query.trim().replace(Regex("""\s+"""), "-")
        val encodedSlug = URLEncoder.encode(slugQuery, StandardCharsets.UTF_8.toString())
        val url = if (page <= 1) {
            "$baseUrl/search/$encodedSlug/"
        } else {
            "$baseUrl/search/$encodedSlug/$page/"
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
        val html = doc.html()

        // 1. Check direct KVS download links (e.g., 1080p / 720p MP4)
        val downloadLinks = doc.select("a.tag_item_download[href], a[href*=download=true]")
            .mapNotNull { el ->
                val href = el.absUrl("href")
                val label = el.text()
                if (href.startsWith("http")) href to label else null
            }

        val bestDownload = downloadLinks.firstOrNull { it.second.contains("720") }?.first
            ?: downloadLinks.firstOrNull { it.second.contains("1080") }?.first
            ?: downloadLinks.firstOrNull()?.first

        if (!bestDownload.isNullOrBlank()) {
            return StreamSource.DirectStream(
                url = bestDownload,
                headers = mapOf(
                    "Referer" to videoPageUrl,
                    "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                )
            )
        }

        // 2. Fallback to KVS flashvars video_url / video_alt_url in page script
        val kvsRegex = Regex("""video_(?:alt_)?url\d*\s*:\s*['"](https?://[^'"]+)['"]""")
        val genericRegex = Regex("""(https?://[^"'\s<>]+\.(?:m3u8|mp4)(?:\?[^"'\s<>]*)?)""")

        val candidates = (
            kvsRegex.findAll(html).map { it.groupValues[1] } +
                genericRegex.findAll(html).map { it.groupValues[1] }
            ).filter { url ->
            url.startsWith("http") &&
                !url.contains("preview", ignoreCase = true) &&
                !url.contains("thumb", ignoreCase = true)
        }.toList()

        val bestStream = candidates.firstOrNull()
        return if (!bestStream.isNullOrBlank()) {
            StreamSource.DirectStream(
                url = bestStream,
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
