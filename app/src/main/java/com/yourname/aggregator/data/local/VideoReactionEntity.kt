package com.yourname.aggregator.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "video_reactions")
data class VideoReactionEntity(
    @PrimaryKey
    val videoId: String,
    /** 1 = Thumbs Up, -1 = Thumbs Down */
    val reaction: Int,
    val updatedAt: Long = System.currentTimeMillis()
)

fun List<VideoReactionEntity>.reactionFor(videoId: String): Int =
    firstOrNull { it.videoId == videoId }?.reaction ?: 0
