package com.yourname.aggregator.data.providers.impl

import com.yourname.aggregator.core.model.StreamSource
import com.yourname.aggregator.core.model.VideoItem
import com.yourname.aggregator.core.network.NetworkClient
import com.yourname.aggregator.core.network.SafeFetch
import com.yourname.aggregator.data.providers.SiteProvider
import org.jsoup.nodes.Document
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
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.toString())
        val url = if (page <= 1) {
            "$baseUrl/search/$encoded"
        } else {
            "$baseUrl/search/$encoded/${page - 1}"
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
            "$baseUrl/best"
        } else {
            "$baseUrl/best/${page - 1}"
        }
        val doc = SafeFetch.fetchDocument(
            url = url,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        return parseCards(doc)
    }

    override suspend fun resolveStream(videoPageUrl: String): StreamSource {
        val normalizedPageUrl = normalizeXnxxVideoUrl(videoPageUrl)
        val rawHtml = SafeFetch.fetchText(
            url = normalizedPageUrl,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        val html = rawHtml.replace("\\/", "/")

        val hlsUrl = Regex(
            """setVideoHLS\(\s*['"](https?://[^'"]+)['"]\s*\)""",
            RegexOption.IGNORE_CASE
        ).find(html)?.groupValues?.get(1)

        val highMp4Url = Regex(
            """setVideoUrlHigh\(\s*['"](https?://[^'"]+)['"]\s*\)""",
            RegexOption.IGNORE_CASE
        ).find(html)?.groupValues?.get(1)

        val lowMp4Url = Regex(
            """setVideoUrlLow\(\s*['"](https?://[^'"]+)['"]\s*\)""",
            RegexOption.IGNORE_CASE
        ).find(html)?.groupValues?.get(1)

        val genericM3u8 = Regex(
            """(https?://[^"'\s<>]+\.m3u8(?:\?[^"'\s<>]*)?)""",
            RegexOption.IGNORE_CASE
        ).findAll(html)
            .map { it.groupValues[1] }
            .firstOrNull { !it.contains("preview", ignoreCase = true) }

        val genericMp4 = Regex(
            """(https?://[^"'\s<>]+\.mp4(?:\?[^"'\s<>]*)?)""",
            RegexOption.IGNORE_CASE
        ).findAll(html)
            .map { it.groupValues[1] }
            .firstOrNull {
                !it.contains("preview", ignoreCase = true) &&
                    !it.contains("thumb", ignoreCase = true)
            }

        val bestStream = hlsUrl ?: highMp4Url ?: genericM3u8 ?: lowMp4Url ?: genericMp4

        return if (!bestStream.isNullOrBlank()) {
            StreamSource.DirectStream(
                url = bestStream,
                headers = mapOf(
                    "Referer" to normalizedPageUrl,
                    "Origin" to baseUrl,
                    "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                )
            )
        } else {
            StreamSource.WebFallback(normalizedPageUrl)
        }
    }

    private fun parseCards(doc: Document): List<VideoItem> {
        val cards = doc.select("div.thumb-block")
        val results = mutableListOf<VideoItem>()

        for (card in cards) {
            val linkEl = card.selectFirst("div.thumb-under p.title a[href*=/video-]")
                ?: card.selectFirst("div.thumb a[href*=/video-]")
                ?: card.selectFirst("a[href*=/video-]")
                ?: continue

            val rawHref = linkEl.absUrl("href")
                .ifBlank {
                    val rel = linkEl.attr("href")
                    if (rel.startsWith("/")) "$baseUrl$rel" else rel
                }
                .substringBefore("#")
                .substringBefore("?")

            val pageUrl = normalizeXnxxVideoUrl(rawHref)
            if (!pageUrl.contains("/video-")) continue

            val imgEl = card.selectFirst("div.thumb img, img")
            val title = linkEl.attr("title")
                .ifBlank { linkEl.text() }
                .ifBlank { imgEl?.attr("alt").orEmpty() }
                .trim()
            if (title.isBlank()) continue

            val thumb = listOf("data-src", "data-lazy-src", "src")
                .firstNotNullOfOrNull { attr ->
                    imgEl?.absUrl(attr)?.takeIf { it.startsWith("http") && !it.startsWith("data:") }
                }.orEmpty()

            val metaText = card.selectFirst("p.metadata")?.text().orEmpty()
            val durationMatch = Regex("""(\d+\s*(?:h|min|sec)(?:\s*\d+\s*(?:min|sec))?|\d{1,2}:\d{2}(?::\d{2})?)""")
                .find(metaText)?.value.orEmpty()

            val videoIdToken = pageUrl.substringAfter("/video-", "").substringBefore("/")
                .ifBlank { pageUrl.hashCode().toUInt().toString(16) }

            results.add(
                VideoItem(
                    id = "${id}_$videoIdToken",
                    sourceId = id,
                    sourceName = displayName,
                    title = title,
                    pageUrl = pageUrl,
                    thumbnailUrl = thumb,
                    durationSeconds = parseXnxxDuration(durationMatch),
                    durationFormatted = durationMatch
                )
            )
        }

        return results.distinctBy { it.id }
    }

    private fun normalizeXnxxVideoUrl(rawUrl: String): String {
        val cleaned = rawUrl.trim()
            .replace("http://", "https://")
            .replace("https://xnxx.com/", "https://www.xnxx.com/")
            .substringBefore("#")
            .substringBefore("?")

        val videoIndex = cleaned.indexOf("/video-")
        if (videoIndex == -1) return cleaned

        val afterVideo = cleaned.substring(videoIndex + "/video-".length)
        return if (!afterVideo.contains("/")) {
            "$cleaned/watch"
        } else {
            cleaned
        }
    }

    private fun parseXnxxDuration(raw: String): Int {
        if (raw.isBlank()) return 0
        if (raw.contains(":")) {
            return SiteProvider.parseDurationToSeconds(raw)
        }
        val hours = Regex("""(\d+)\s*h""").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val mins = Regex("""(\d+)\s*min""").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val secs = Regex("""(\d+)\s*sec""").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return (hours * 3600) + (mins * 60) + secs
    }
}
