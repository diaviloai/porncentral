package com.yourname.aggregator.data.local

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface RecommendationDao {

    @Query("SELECT * FROM video_reactions")
    fun observeAllReactions(): Flow<List<VideoReactionEntity>>

    @Query("SELECT * FROM video_reactions WHERE videoId = :videoId LIMIT 1")
    suspend fun getReaction(videoId: String): VideoReactionEntity?

    @Upsert
    suspend fun upsertReaction(entity: VideoReactionEntity)

    @Query("DELETE FROM video_reactions WHERE videoId = :videoId")
    suspend fun deleteReaction(videoId: String)

    @Query("SELECT * FROM tag_scores WHERE score > 0 ORDER BY score DESC, updatedAt DESC LIMIT :limit")
    fun observeTopPositiveTags(limit: Int = 20): Flow<List<TagScoreEntity>>

    @Query("SELECT * FROM tag_scores WHERE score > 0 ORDER BY score DESC, updatedAt DESC LIMIT :limit")
    suspend fun getTopPositiveTags(limit: Int = 20): List<TagScoreEntity>

    @Query("SELECT tag FROM tag_scores WHERE score <= :threshold")
    suspend fun getDislikedTags(threshold: Int = -3): List<String>

    @Query("SELECT * FROM tag_scores WHERE tag = :tag LIMIT 1")
    suspend fun getTagScore(tag: String): TagScoreEntity?

    @Upsert
    suspend fun upsertTagScore(entity: TagScoreEntity)

    @Query("DELETE FROM tag_scores WHERE score = 0")
    suspend fun pruneZeroScores()

    @Transaction
    suspend fun adjustTagScores(tags: List<String>, delta: Int) {
        if (tags.isEmpty() || delta == 0) return
        val now = System.currentTimeMillis()
        for (rawTag in tags) {
            val cleanTag = rawTag.trim().lowercase()
            if (cleanTag.isEmpty()) continue
            val existing = getTagScore(cleanTag)
            val updatedScore = (existing?.score ?: 0) + delta
            upsertTagScore(
                TagScoreEntity(
                    tag = cleanTag,
                    score = updatedScore,
                    updatedAt = now
                )
            )
        }
        pruneZeroScores()
    }
}
