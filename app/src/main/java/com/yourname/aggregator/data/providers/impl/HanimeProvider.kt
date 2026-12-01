package com.yourname.aggregator.data.providers.impl

import com.yourname.aggregator.core.model.StreamSource
import com.yourname.aggregator.core.model.VideoItem
import com.yourname.aggregator.core.network.NetworkClient
import com.yourname.aggregator.core.network.SafeFetch
import com.yourname.aggregator.data.providers.SiteProvider
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class HanimeProvider : SiteProvider {

    override val id: String = "hanime"
    override val displayName: String = "Hanime.tv"
    override val baseUrl: String = "https://hanime.tv"

    override suspend fun search(query: String, page: Int): List<VideoItem> {
        return querySearchApi(
            searchText = query.trim(),
            orderBy = "created_at_unix",
            page = (page - 1).coerceAtLeast(0)
        )
    }

    override suspend fun getTrending(page: Int): List<VideoItem> {
        return querySearchApi(
            searchText = "",
            orderBy = "views",
            page = (page - 1).coerceAtLeast(0)
        )
    }

    override suspend fun resolveStream(videoPageUrl: String): StreamSource {
        val slug = videoPageUrl.trimEnd('/').substringAfterLast("/")
        if (slug.isNotBlank()) {
            val apiStream = runCatching {
                val jsonText = SafeFetch.fetchText(
                    url = "$baseUrl/api/v8/video?id=$slug",
                    referer = videoPageUrl,
                    extraHeaders = mapOf(
                        "User-Agent" to NetworkClient.DESKTOP_USER_AGENT,
                        "Accept" to "application/json"
                    )
                )
                extractStreamFromVideoJson(jsonText)
            }.getOrNull()

            if (!apiStream.isNullOrBlank()) {
                return StreamSource.DirectStream(
                    url = apiStream,
                    headers = mapOf(
                        "Referer" to videoPageUrl,
                        "User-Agent" to NetworkClient.DESKTOP_USER_AGENT
                    )
                )
            }
        }

        return StreamSource.WebFallback(videoPageUrl)
    }

    private suspend fun querySearchApi(
        searchText: String,
        orderBy: String,
        page: Int
    ): List<VideoItem> {
        val payload = JSONObject().apply {
            put("search_text", searchText)
            put("tags", JSONArray())
            put("tags_mode", "AND")
            put("brands", JSONArray())
            put("blacklist", JSONArray())
            put("order_by", orderBy)
            put("ordering", "desc")
            put("page", page)
        }

        val request = Request.Builder()
            .url("https://search.htv-services.com/")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("User-Agent", NetworkClient.DESKTOP_USER_AGENT)
            .header("Accept", "application/json")
            .header("Origin", baseUrl)
            .header("Referer", "$baseUrl/")
            .build()

        val rawResponse = NetworkClient.okHttpClient.newCall(request).awaitString()
        val root = JSONObject(rawResponse)
        val hitsRaw = root.optString("hits")
        if (hitsRaw.isBlank()) return emptyList()

        val hitsArray = JSONArray(hitsRaw)
        val results = mutableListOf<VideoItem>()

        for (i in 0 until hitsArray.length()) {
            val item = hitsArray.optJSONObject(i) ?: continue
            val videoId = item.optInt("id", 0)
            val slug = item.optString("slug").trim()
            val name = item.optString("name").trim()
            if (slug.isBlank() || name.isBlank()) continue

            val coverUrl = item.optString("cover_url")
                .ifBlank { item.optString("poster_url") }
            val durationMs = item.optLong("duration_in_ms", 0L)
            val durationSeconds = (durationMs / 1000L).toInt()
            val views = item.optLong("views", -1L).takeIf { it >= 0 }

            val tagsList = mutableListOf<String>()
            val tagsArray = item.optJSONArray("tags")
            if (tagsArray != null) {
                for (t in 0 until tagsArray.length()) {
                    val tag = tagsArray.optString(t).trim()
                    if (tag.isNotEmpty()) tagsList.add(tag)
                }
            }

            results.add(
                VideoItem(
                    id = "${id}_${if (videoId != 0) videoId else slug}",
                    sourceId = id,
                    sourceName = displayName,
                    title = name,
                    pageUrl = "$baseUrl/videos/hentai/$slug",
                    thumbnailUrl = coverUrl,
                    durationSeconds = durationSeconds,
                    durationFormatted = formatSeconds(durationSeconds),
                    views = views,
                    tags = tagsList
                )
            )
        }

        return results
    }

    private fun extractStreamFromVideoJson(rawJson: String): String? {
        val root = JSONObject(rawJson)
        val servers = root.optJSONObject("videos_manifest")
            ?.optJSONArray("servers") ?: return null

        var fallbackUrl: String? = null
        for (s in 0 until servers.length()) {
            val streams = servers.optJSONObject(s)?.optJSONArray("streams") ?: continue
            for (i in 0 until streams.length()) {
                val stream = streams.optJSONObject(i) ?: continue
                val url = stream.optString("url").trim()
                if (!url.startsWith("http")) continue
                val height = stream.optString("height")
                if (height == "720" || height == "1080") return url
                if (fallbackUrl == null) fallbackUrl = url
            }
        }
        return fallbackUrl
    }

    private fun formatSeconds(totalSeconds: Int): String {
        if (totalSeconds <= 0) return ""
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    private suspend fun Call.awaitString(): String =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { runCatching { cancel() } }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!res.isSuccessful) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(IOException("HTTP ${res.code}"))
                            }
                            return
                        }
                        val body = res.body?.string().orEmpty()
                        if (continuation.isActive) continuation.resume(body)
                    }
                }
            })
        }
}
