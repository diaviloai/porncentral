package com.yourname.aggregator.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "viewed_videos")
data class ViewedVideoEntity(
    @PrimaryKey
    val videoId: String,
    val viewedAt: Long = System.currentTimeMillis()
)
