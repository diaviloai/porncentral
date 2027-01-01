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
        val searchUrl = if (page <= 1) {
            "$baseUrl/search/$encodedSlug/"
        } else {
            "$baseUrl/search/$encodedSlug/$page/"
        }

        val doc = SafeFetch.fetchDocument(
            url = searchUrl,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        return parseCards(doc)
    }

    override suspend fun getTrending(page: Int): List<VideoItem> {
        val primaryUrl = if (page <= 1) {
            "$baseUrl/most-popular/"
        } else {
            "$baseUrl/most-popular/$page/"
        }

        val primaryDoc = SafeFetch.fetchDocument(
            url = primaryUrl,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        val primaryResults = parseCards(primaryDoc)
        if (primaryResults.isNotEmpty()) return primaryResults

        // Fallback if /most-popular/ returns empty
        val fallbackUrl = if (page <= 1) {
            "$baseUrl/latest-updates/"
        } else {
            "$baseUrl/latest-updates/$page/"
        }
        val fallbackDoc = SafeFetch.fetchDocument(
            url = fallbackUrl,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        return parseCards(fallbackDoc)
    }

    override suspend fun resolveStream(videoPageUrl: String): StreamSource {
        val doc = SafeFetch.fetchDocument(
            url = videoPageUrl,
            referer = "$baseUrl/",
            extraHeaders = desktopHeaders
        )
        val normalizedHtml = doc.html().replace("\\/", "/")

        // 1. JSON-LD contentUrl
        val jsonLdUrls = Regex(
            """"contentUrl"\s*:\s*"(https?://[^"]+)"""",
            RegexOption.IGNORE_CASE
        ).findAll(normalizedHtml)
            .map { it.groupValues[1].trim() }
            .filter { isCleanVideoUrl(it) }
            .toList()

        // 2. Direct <video><source> tags
        val sourceTagUrls = doc.select("video source[src], video[src]")
            .mapNotNull { el ->
                val raw = el.absUrl("src").ifBlank { el.attr("src") }.trim()
                normalizeStreamUrl(raw).takeIf { isCleanVideoUrl(it) }
            }

        // 3. Direct KVS download links
        val downloadLinks = doc.select("a.tag_item_download[href], a[href*=download=true], a[href*=get_file]")
            .mapNotNull { el ->
                val href = normalizeStreamUrl(el.absUrl("href").trim())
                val label = el.text()
                if (isCleanVideoUrl(href)) href to label else null
            }

        val bestDownload = downloadLinks.firstOrNull { it.second.contains("720") }?.first
            ?: downloadLinks.firstOrNull { it.second.contains("1080") }?.first
            ?: downloadLinks.firstOrNull()?.first

        // 4. KVS flashvars video_url / video_alt_url
        val kvsRegex = Regex(
            """video_(?:alt_)?url\d*\s*[:=]\s*['"]((?:function/\d+/)?https?://[^'"]+)['"]""",
            RegexOption.IGNORE_CASE
        )
        val kvsUrls = kvsRegex.findAll(normalizedHtml)
            .map { normalizeStreamUrl(it.groupValues[1].trim()) }
            .filter { isCleanVideoUrl(it) }
            .toList()

        val bestStream = jsonLdUrls.firstOrNull()
            ?: sourceTagUrls.firstOrNull()
            ?: bestDownload
            ?: kvsUrls.firstOrNull()

        if (!bestStream.isNullOrBlank()) {
            return StreamSource.DirectStream(
                url = bestStream,
                headers = mapOf(
                    "Referer" to videoPageUrl,
                    "Origin" to baseUrl,
                    "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                )
            )
        }

        // 5. Fallback: iframe scan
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
                    "Origin" to baseUrl,
                    "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                )
            )
        }

        return StreamSource.WebFallback(videoPageUrl)
    }

    private fun normalizeStreamUrl(raw: String): String {
        val trimmed = raw.trim()
        val withoutFunc = trimmed.replace(Regex("""^function/\d+/"""), "")
        return if (withoutFunc.startsWith("//")) "https:$withoutFunc" else withoutFunc
    }

    private fun isCleanVideoUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http")) return false
        val blocked = listOf("preview", "thumb", "sprite", "banner", "preroll", "vast", "promo")
        return blocked.none { lower.contains(it) }
    }

    private fun parseCards(doc: Document): List<VideoItem> {
        val cards = doc.select("div.item, div.thumb, article")
        val results = mutableListOf<VideoItem>()

        for (card in cards) {
            val linkEl = card.selectFirst("a[href*=/video/], a[href*=/videos/], a.th") ?: continue
            val rawHref = linkEl.absUrl("href").ifBlank { linkEl.attr("href") }.substringBefore("#")
            val pageUrl = when {
                rawHref.startsWith("//") -> "https:$rawHref"
                rawHref.startsWith("/") -> "$baseUrl$rawHref"
                else -> rawHref
            }
            if (!pageUrl.startsWith("http")) continue
            if (!pageUrl.contains("/video/") && !pageUrl.contains("/videos/")) continue

            val imgEl = card.selectFirst("img")
            val title = linkEl.attr("title")
                .ifBlank { card.selectFirst("strong.title, .title, .item_title, h2, h3")?.text().orEmpty() }
                .ifBlank { imgEl?.attr("alt").orEmpty() }
                .trim()
            if (title.isBlank()) continue

            val thumb = listOf("data-original", "data-src", "data-lazy-src", "src")
                .firstNotNullOfOrNull { attr ->
                    val raw = imgEl?.absUrl(attr).orEmpty()
                        .ifBlank { imgEl?.attr(attr).orEmpty() }
                        .trim()
                    val normalized = when {
                        raw.startsWith("//") -> "https:$raw"
                        raw.startsWith("/") -> "$baseUrl$raw"
                        else -> raw
                    }
                    normalized.takeIf { it.startsWith("http") && !it.startsWith("data:") }
                }.orEmpty()
            if (thumb.isBlank()) continue

            val preview = imgEl?.attr("data-preview")?.takeIf { it.startsWith("http") }
            val durationText = card.selectFirst("div.duration, .duration, span.time")?.text()?.trim().orEmpty()
            val rawId = card.attr("data-id")
                .ifBlank {
                    pageUrl.substringAfter("/video/", "")
                        .ifBlank { pageUrl.substringAfter("/videos/", "") }
                        .substringBefore("/")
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

        // Broad fallback if wrapper class names changed
        if (results.isEmpty()) {
            val seen = HashSet<String>()
            for (link in doc.select("a:has(img)")) {
                val rawHref = link.absUrl("href").ifBlank { link.attr("href") }.substringBefore("#")
                val pageUrl = when {
                    rawHref.startsWith("//") -> "https:$rawHref"
                    rawHref.startsWith("/") -> "$baseUrl$rawHref"
                    else -> rawHref
                }
                if (!pageUrl.startsWith(baseUrl)) continue
                if (!pageUrl.contains("/video/") && !pageUrl.contains("/videos/")) continue
                if (!seen.add(pageUrl)) continue

                val imgEl = link.selectFirst("img")
                val thumb = listOf("data-original", "data-src", "data-lazy-src", "src")
                    .firstNotNullOfOrNull { attr ->
                        val raw = imgEl?.absUrl(attr).orEmpty()
                            .ifBlank { imgEl?.attr(attr).orEmpty() }
                            .trim()
                        val normalized = if (raw.startsWith("//")) "https:$raw" else raw
                        normalized.takeIf { it.startsWith("http") && !it.startsWith("data:") }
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

        return results.distinctBy { it.id }
    }
}
