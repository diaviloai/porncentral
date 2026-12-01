package com.yourname.aggregator.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "tag_scores")
data class TagScoreEntity(
    @PrimaryKey
    val tag: String,
    val score: Int,
    val updatedAt: Long = System.currentTimeMillis()
)
