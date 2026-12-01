package com.yourname.aggregator.data.providers.impl

import com.yourname.aggregator.core.model.StreamSource
import com.yourname.aggregator.core.model.VideoItem
import com.yourname.aggregator.core.network.NetworkClient
import com.yourname.aggregator.core.network.SafeFetch
import com.yourname.aggregator.data.providers.SiteProvider
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class PornhubProvider : SiteProvider {

    override val id: String = "pornhub"
    override val displayName: String = "Pornhub"
    override val baseUrl: String = "https://www.pornhub.com"

    private val desktopHeaders = mapOf(
        "User-Agent" to NetworkClient.DESKTOP_USER_AGENT,
        "Cookie" to "accessAgeDisclaimerPH=1; platform=pc"
    )

    override suspend fun search(query: String, page: Int): List<VideoItem> {
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.toString())
        val url = "$baseUrl/video/search?search=$encoded&page=$page"
        val doc = SafeFetch.fetchDocument(
            url = url,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        return parseCards(doc)
    }

    override suspend fun getTrending(page: Int): List<VideoItem> {
        val url = "$baseUrl/video?page=$page"
        val doc = SafeFetch.fetchDocument(
            url = url,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        return parseCards(doc)
    }

    override suspend fun resolveStream(videoPageUrl: String): StreamSource {
        val desktopUrl = videoPageUrl.replace("://m.pornhub.com", "://www.pornhub.com")
        val html = SafeFetch.fetchText(
            url = desktopUrl,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )

        val jsonUrlRegex = Regex(""""(?:videoUrl|quality_1080p|quality_720p|quality_480p)"\s*:\s*"(https?:\\?/\\?/[^"]+)"""")
        val genericStreamRegex = Regex("""(https?:\\?/\\?/[^"'\s\\<>]+\.(?:m3u8|mp4)(?:\?[^"'\s\\<>]*)?)""")

        val candidates = (
            jsonUrlRegex.findAll(html).map { it.groupValues[1].replace("\\/", "/") } +
                genericStreamRegex.findAll(html).map { it.groupValues[1].replace("\\/", "/") }
            ).filter { url ->
            url.startsWith("http") &&
                !url.contains("preview", ignoreCase = true) &&
                !url.contains("thumb", ignoreCase = true)
        }.toList()

        val bestUrl = candidates.firstOrNull { it.contains("720", ignoreCase = true) || it.contains(".m3u8") }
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
        val cards = doc.select("li.pcVideoListItem, div.videoblock, li[data-video-vkey]")
        val results = mutableListOf<VideoItem>()

        for (card in cards) {
            val linkEl = card.selectFirst("a[href*=/view_video.php]") ?: continue
            val pageUrl = linkEl.absUrl("href").substringBefore("#")
            if (pageUrl.isBlank()) continue

            val title = card.selectFirst("span.title a, a[title]")?.let { el ->
                el.attr("title").ifBlank { el.text() }
            }?.trim().orEmpty()
            if (title.isBlank()) continue

            val imgEl = card.selectFirst("img")
            val thumb = listOf("data-mediumthumb", "data-thumb_url", "data-src", "src")
                .firstNotNullOfOrNull { attr ->
                    imgEl?.absUrl(attr)?.takeIf { it.startsWith("http") && !it.contains("blank.gif") }
                }.orEmpty()

            val preview = imgEl?.attr("data-mediabook")?.takeIf { it.startsWith("http") }
            val durationText = card.selectFirst("var.duration, .duration")?.text()?.trim().orEmpty()
            val vkey = card.attr("data-video-vkey").ifBlank {
                pageUrl.substringAfter("viewkey=", "").substringBefore("&")
            }.ifBlank { pageUrl.hashCode().toUInt().toString(16) }

            results.add(
                VideoItem(
                    id = "${id}_$vkey",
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
