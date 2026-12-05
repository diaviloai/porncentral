package com.yourname.aggregator.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ViewedDao {

    @Query("SELECT videoId FROM viewed_videos")
    fun observeAllIds(): Flow<List<String>>

    @Query("SELECT videoId FROM viewed_videos")
    suspend fun getAllIds(): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM viewed_videos WHERE videoId = :videoId)")
    suspend fun isViewed(videoId: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun markViewed(entity: ViewedVideoEntity)

    @Query("DELETE FROM viewed_videos WHERE videoId = :videoId")
    suspend fun unmarkViewed(videoId: String)

    @Query("DELETE FROM viewed_videos")
    suspend fun clearAll()
}
