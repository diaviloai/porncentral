package com.yourname.aggregator.data.repository

import com.yourname.aggregator.core.model.SearchFilter
import com.yourname.aggregator.core.model.SortOrder
import com.yourname.aggregator.core.model.StreamSource
import com.yourname.aggregator.core.model.VideoItem
import com.yourname.aggregator.data.local.FavoriteDao
import com.yourname.aggregator.data.local.FavoriteEntity
import com.yourname.aggregator.data.local.PreferenceDao
import com.yourname.aggregator.data.local.RecommendationDao
import com.yourname.aggregator.data.local.TagScoreEntity
import com.yourname.aggregator.data.local.VideoReactionEntity
import com.yourname.aggregator.data.local.ViewedDao
import com.yourname.aggregator.data.local.ViewedVideoEntity
import com.yourname.aggregator.data.providers.ProviderRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class AggregatedResult(
    val videos: List<VideoItem>,
    val failedSources: List<String> = emptyList()
)

private data class FilterResult(
    val videos: List<VideoItem>,
    val rawCount: Int,
    val droppedInvalid: Int,
    val droppedExcludedId: Int,
    val droppedDuration: Int,
    val droppedExcludedTag: Int
)

class VideoRepository(
    private val registry: ProviderRegistry,
    private val favoriteDao: FavoriteDao,
    private val preferenceDao: PreferenceDao,
    private val recommendationDao: RecommendationDao,
    private val viewedDao: ViewedDao
) {

    suspend fun search(
        query: String,
        page: Int = 1,
        filter: SearchFilter = SearchFilter()
    ): AggregatedResult = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return@withContext AggregatedResult(emptyList())

        val activeProviders = registry.getActive(filter.enabledSourceIds)
        val failedSources = mutableListOf<String>()

        if (activeProviders.isEmpty()) {
            failedSources.add("Debug: active=[] filterIds=${filter.enabledSourceIds}")
            return@withContext AggregatedResult(emptyList(), failedSources)
        }

        val perSiteResults: List<List<VideoItem>> = supervisorScope {
            activeProviders.map { provider ->
                async {
                    val result = withTimeoutOrNull(8_000L) {
                        runCatching { provider.search(cleanQuery, page) }.getOrNull()
                    }
                    if (result == null) {
                        synchronized(failedSources) { failedSources.add(provider.displayName) }
                        emptyList()
                    } else {
                        result
                    }
                }
            }.awaitAll()
        }

        val dislikedIds = getDislikedVideoIds()
        val filterResult = mergeAndFilterWithStats(
            buckets = perSiteResults,
            filter = filter,
            excludedVideoIds = dislikedIds
        )

        if (filterResult.videos.isEmpty()) {
            val activeIds = activeProviders.map { it.id }
            failedSources.add(
                "Debug: active=$activeIds raw=${filterResult.rawCount} " +
                    "invalid=${filterResult.droppedInvalid} " +
                    "exclId=${filterResult.droppedExcludedId} " +
                    "dur=${filterResult.droppedDuration} " +
                    "exclTag=${filterResult.droppedExcludedTag} " +
                    "minD=${filter.minDurationSeconds} maxD=${filter.maxDurationSeconds}"
            )
        }

        AggregatedResult(videos = filterResult.videos, failedSources = failedSources)
    }

    suspend fun getHomeFeed(
        page: Int = 1,
        filter: SearchFilter = SearchFilter()
    ): AggregatedResult = withContext(Dispatchers.IO) {
        val savedKeywords = preferenceDao.observeKeywords().first()
            .map { it.keyword.trim() }
            .filter { it.isNotEmpty() }

        val activeProviders = registry.getActive(filter.enabledSourceIds)
        val failedSources = mutableListOf<String>()

        if (activeProviders.isEmpty()) {
            failedSources.add("Debug: active=[] filterIds=${filter.enabledSourceIds}")
            return@withContext AggregatedResult(emptyList(), failedSources)
        }

        val buckets: List<List<VideoItem>> = supervisorScope {
            if (savedKeywords.isEmpty()) {
                activeProviders.map { provider ->
                    async {
                        val items = withTimeoutOrNull(8_000L) {
                            runCatching { provider.getTrending(page) }.getOrNull()
                        }
                        if (items == null) {
                            synchronized(failedSources) { failedSources.add(provider.displayName) }
                            emptyList()
                        } else {
                            items
                        }
                    }
                }.awaitAll()
            } else {
                val selectedKeywords = savedKeywords.shuffled().take(3)
                selectedKeywords.flatMap { keyword ->
                    activeProviders.map { provider ->
                        async {
                            withTimeoutOrNull(8_000L) {
                                runCatching { provider.search(keyword, page) }.getOrDefault(emptyList())
                            } ?: emptyList()
                        }
                    }
                }.awaitAll()
            }
        }

        val hiddenIds = getDislikedVideoIds() + getViewedVideoIds()
        val filterResult = mergeAndFilterWithStats(
            buckets = buckets,
            filter = filter,
            excludedVideoIds = hiddenIds
        )

        if (filterResult.videos.isEmpty()) {
            val activeIds = activeProviders.map { it.id }
            failedSources.add(
                "Debug: active=$activeIds raw=${filterResult.rawCount} " +
                    "invalid=${filterResult.droppedInvalid} " +
                    "exclId=${filterResult.droppedExcludedId} " +
                    "dur=${filterResult.droppedDuration} " +
                    "exclTag=${filterResult.droppedExcludedTag} " +
                    "kw=$savedKeywords"
            )
        }

        AggregatedResult(videos = filterResult.videos, failedSources = failedSources)
    }

    suspend fun getRecommendedFeed(
        page: Int = 1,
        filter: SearchFilter = SearchFilter()
    ): AggregatedResult = withContext(Dispatchers.IO) {
        val topTags = recommendationDao.getTopPositiveTags(limit = 15)
        if (topTags.isEmpty()) {
            return@withContext AggregatedResult(emptyList())
        }

        val tagWeights = topTags.associate { it.tag.lowercase() to it.score }
        val dislikedTags = recommendationDao.getDislikedTags(threshold = -3)
            .map { it.lowercase() }
            .toSet()

        val primaryTags = topTags.take(2).map { it.tag }
        val exploratoryTag = topTags.drop(2).shuffled().take(1).map { it.tag }
        val queryTags = (primaryTags + exploratoryTag).distinct()

        val activeProviders = registry.getActive(filter.enabledSourceIds)
        val failedSources = mutableListOf<String>()

        val buckets: List<List<VideoItem>> = supervisorScope {
            queryTags.flatMap { tag ->
                activeProviders.map { provider ->
                    async {
                        val items = withTimeoutOrNull(8_000L) {
                            runCatching { provider.search(tag, page) }.getOrNull()
                        }
                        if (items == null) {
                            synchronized(failedSources) { failedSources.add(provider.displayName) }
                            emptyList()
                        } else {
                            items
                        }
                    }
                }
            }.awaitAll()
        }

        val hiddenIds = getDislikedVideoIds() + getViewedVideoIds()
        val effectiveFilter = filter.copy(
            excludedTags = filter.excludedTags + dislikedTags
        )

        val baseFiltered = mergeAndFilterWithStats(
            buckets = buckets,
            filter = effectiveFilter,
            excludedVideoIds = hiddenIds
        ).videos

        val ranked = if (filter.sortOrder == SortOrder.RELEVANCE) {
            baseFiltered.sortedByDescending { video ->
                scoreVideoAffinity(video, tagWeights)
            }
        } else {
            baseFiltered
        }

        AggregatedResult(
            videos = ranked,
            failedSources = failedSources.distinct()
        )
    }

    suspend fun resolveStream(video: VideoItem): StreamSource = withContext(Dispatchers.IO) {
        val provider = registry.getById(video.sourceId)
            ?: return@withContext StreamSource.WebFallback(video.pageUrl)

        withTimeoutOrNull(8_000L) {
            runCatching { provider.resolveStream(video.pageUrl) }.getOrNull()
        } ?: StreamSource.WebFallback(video.pageUrl)
    }

    // --- Viewed History ---

    fun observeViewedIds(): Flow<Set<String>> =
        viewedDao.observeAllIds().map { it.toSet() }

    suspend fun markAsViewed(videoId: String) = withContext(Dispatchers.IO) {
        viewedDao.markViewed(ViewedVideoEntity(videoId = videoId))
    }

    suspend fun toggleViewed(videoId: String) = withContext(Dispatchers.IO) {
        if (viewedDao.isViewed(videoId)) {
            viewedDao.unmarkViewed(videoId)
        } else {
            viewedDao.markViewed(ViewedVideoEntity(videoId = videoId))
        }
    }

    suspend fun clearViewedHistory() = withContext(Dispatchers.IO) {
        viewedDao.clearAll()
    }

    private suspend fun getViewedVideoIds(): Set<String> =
        viewedDao.getAllIds().toSet()

    // --- Favorites ---

    fun observeFavorites(): Flow<List<VideoItem>> =
        favoriteDao.observeAll().map { entities -> entities.map { it.toVideoItem() } }

    fun observeFavoriteIds(): Flow<Set<String>> =
        favoriteDao.observeAllIds().map { it.toSet() }

    suspend fun toggleFavorite(video: VideoItem) = withContext(Dispatchers.IO) {
        if (favoriteDao.exists(video.id)) {
            favoriteDao.deleteById(video.id)
        } else {
            favoriteDao.upsert(FavoriteEntity.fromVideoItem(video))
        }
    }

    // --- Thumbs Up / Thumbs Down Reactions & Tag Learning ---

    fun observeReactions(): Flow<List<VideoReactionEntity>> =
        recommendationDao.observeAllReactions()

    fun observeTopLikedTags(limit: Int = 15): Flow<List<TagScoreEntity>> =
        recommendationDao.observeTopPositiveTags(limit)

    suspend fun rateVideo(video: VideoItem, targetReaction: Int) = withContext(Dispatchers.IO) {
        val existingReaction = recommendationDao.getReaction(video.id)?.reaction ?: 0
        val newReaction = if (existingReaction == targetReaction) 0 else targetReaction
        val delta = newReaction - existingReaction

        if (newReaction == 0) {
            recommendationDao.deleteReaction(video.id)
        } else {
            recommendationDao.upsertReaction(
                VideoReactionEntity(
                    videoId = video.id,
                    reaction = newReaction
                )
            )
        }

        val extractedTags = extractLearningTags(video)
        if (delta != 0 && extractedTags.isNotEmpty()) {
            recommendationDao.adjustTagScores(extractedTags, delta * 2)
        }
    }

    private suspend fun getDislikedVideoIds(): Set<String> =
        recommendationDao.observeAllReactions().first()
            .filter { it.reaction < 0 }
            .map { it.videoId }
            .toSet()

    private fun extractLearningTags(video: VideoItem): List<String> {
        val explicitTags = video.tags
            .map { it.trim().lowercase() }
            .filter { it.length >= 2 }

        if (explicitTags.isNotEmpty()) {
            return explicitTags.distinct().take(10)
        }

        return video.title
            .lowercase()
            .replace(Regex("""[^a-z0-9\s-]"""), " ")
            .split(Regex("""\s+"""))
            .map { it.trim('-') }
            .filter { word -> word.length >= 4 && word !in TITLE_STOP_WORDS }
            .distinct()
            .take(5)
    }

    private fun scoreVideoAffinity(video: VideoItem, tagWeights: Map<String, Int>): Int {
        var score = 0
        val lowerTitle = video.title.lowercase()
        val lowerTags = video.tags.map { it.lowercase() }.toSet()

        for ((tag, weight) in tagWeights) {
            if (tag in lowerTags) {
                score += weight * 3
            } else if (lowerTitle.contains(tag)) {
                score += weight * 2
            }
        }
        return score
    }

    // --- Internal Merging, Filtering & Sorting ---

    private fun isValidListing(video: VideoItem): Boolean {
        val thumb = video.thumbnailUrl.trim().lowercase()
        val page = video.pageUrl.trim().lowercase()

        if (!page.startsWith("http")) return false
        if (!thumb.startsWith("http")) return false

        val badThumbTokens = listOf("spacer.gif", "noimage", "no-image", "loading.gif")
        if (badThumbTokens.any { thumb.contains(it) }) return false

        val badPageTokens = listOf("/track/", "/click/", "out.php", "popads", "exoclick", "tsyndicate")
        if (badPageTokens.any { page.contains(it) }) return false

        return true
    }

    private fun mergeAndFilterWithStats(
        buckets: List<List<VideoItem>>,
        filter: SearchFilter,
        excludedVideoIds: Set<String>
    ): FilterResult {
        val normalizedExclusions = filter.excludedTags.map { it.lowercase().trim() }.toSet()
        val interleaved = roundRobinInterleave(buckets).distinctBy { it.id }

        var droppedInvalid = 0
        var droppedExcludedId = 0
        var droppedDuration = 0
        var droppedExcludedTag = 0

        val filtered = interleaved.filter { video ->
            if (!isValidListing(video)) {
                droppedInvalid++
                return@filter false
            }
            if (video.id in excludedVideoIds) {
                droppedExcludedId++
                return@filter false
            }

            val matchesMinDuration = video.durationSeconds == 0 ||
                video.durationSeconds >= filter.minDurationSeconds

            val matchesMaxDuration = filter.maxDurationSeconds == null ||
                video.durationSeconds == 0 ||
                video.durationSeconds <= filter.maxDurationSeconds

            if (!matchesMinDuration || !matchesMaxDuration) {
                droppedDuration++
                return@filter false
            }

            val hasExcludedTag = normalizedExclusions.isNotEmpty() &&
                video.tags.any { tag -> tag.lowercase().trim() in normalizedExclusions }

            if (hasExcludedTag) {
                droppedExcludedTag++
                return@filter false
            }

            true
        }

        val sorted = when (filter.sortOrder) {
            SortOrder.RELEVANCE -> filtered
            SortOrder.LONGEST -> filtered.sortedByDescending { it.durationSeconds }
            SortOrder.SHORTEST -> filtered.sortedWith(
                compareBy<VideoItem> { it.durationSeconds == 0 }.thenBy { it.durationSeconds }
            )
            SortOrder.MOST_VIEWED -> filtered.sortedByDescending { it.views ?: -1L }
        }

        return FilterResult(
            videos = sorted,
            rawCount = interleaved.size,
            droppedInvalid = droppedInvalid,
            droppedExcludedId = droppedExcludedId,
            droppedDuration = droppedDuration,
            droppedExcludedTag = droppedExcludedTag
        )
    }

    private fun <T> roundRobinInterleave(lists: List<List<T>>): List<T> {
        if (lists.isEmpty()) return emptyList()
        val maxSize = lists.maxOfOrNull { it.size } ?: 0
        val result = ArrayList<T>(lists.sumOf { it.size })
        for (index in 0 until maxSize) {
            for (list in lists) {
                if (index < list.size) {
                    result.add(list[index])
                }
            }
        }
        return result
    }

    companion object {
        private val TITLE_STOP_WORDS = setOf(
            "with", "from", "that", "this", "have", "your", "what", "when",
            "where", "which", "their", "there", "about", "after", "before",
            "into", "over", "under", "very", "just", "more", "some", "such",
            "only", "other", "than", "then", "them", "these", "those", "will",
            "video", "videos", "watch", "free", "full", "part", "episode",
            "1080p", "720p", "480p", "porn", "sex", "xxx", "hentai"
        )
    }
}
