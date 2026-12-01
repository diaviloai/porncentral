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

class VideoRepository(
    private val registry: ProviderRegistry,
    private val favoriteDao: FavoriteDao,
    private val preferenceDao: PreferenceDao,
    private val recommendationDao: RecommendationDao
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
        val merged = mergeAndFilter(perSiteResults, filter, dislikedIds)
        AggregatedResult(videos = merged, failedSources = failedSources)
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

        val dislikedIds = getDislikedVideoIds()
        val merged = mergeAndFilter(buckets, filter, dislikedIds)
        AggregatedResult(videos = merged, failedSources = failedSources)
    }

    /**
     * Generates a personalized feed using tags learned from Thumbs Up reactions.
     * Ranks returned videos by affinity to the user's liked tag scores.
     */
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

        // Pick top 2 highest-scored tags plus 1 rotating tag from the remaining top pool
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

        val dislikedIds = getDislikedVideoIds()
        val effectiveFilter = filter.copy(
            excludedTags = filter.excludedTags + dislikedTags
        )

        val baseFiltered = mergeAndFilter(buckets, effectiveFilter, dislikedIds)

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

    fun observeReactions(): Flow> =
        recommendationDao.observeAllReactions().map { list ->
            list.associate { it.videoId to it.reaction }
        }

    fun observeTopLikedTags(limit: Int = 15): Flow<List<TagScoreEntity>> =
        recommendationDao.observeTopPositiveTags(limit)

    /**
     * Applies [targetReaction] (1 = Thumbs Up, -1 = Thumbs Down).
     * Tapping the already-active reaction removes it and reverses its tag score delta.
     */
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

        // Fallback when a site's search card didn't include explicit tag chips:
        // extract meaningful keywords from the video title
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

    private fun mergeAndFilter(
        buckets: List<List<VideoItem>>,
        filter: SearchFilter,
        dislikedIds: Set<String>
    ): List<VideoItem> {
        val normalizedExclusions = filter.excludedTags.map { it.lowercase().trim() }.toSet()
        val interleaved = roundRobinInterleave(buckets)

        val filtered = interleaved
            .distinctBy { it.id }
            .filter { video ->
                if (video.id in dislikedIds) return@filter false

                val matchesMinDuration = video.durationSeconds == 0 ||
                    video.durationSeconds >= filter.minDurationSeconds

                val matchesMaxDuration = filter.maxDurationSeconds == null ||
                    video.durationSeconds == 0 ||
                    video.durationSeconds <= filter.maxDurationSeconds

                val hasExcludedTag = normalizedExclusions.isNotEmpty() &&
                    video.tags.any { tag -> tag.lowercase().trim() in normalizedExclusions }

                matchesMinDuration && matchesMaxDuration && !hasExcludedTag
            }

        return when (filter.sortOrder) {
            SortOrder.RELEVANCE -> filtered
            SortOrder.LONGEST -> filtered.sortedByDescending { it.durationSeconds }
            SortOrder.SHORTEST -> filtered.sortedWith(
                compareBy<VideoItem> { it.durationSeconds == 0 }.thenBy { it.durationSeconds }
            )
            SortOrder.MOST_VIEWED -> filtered.sortedByDescending { it.views ?: -1L }
        }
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
