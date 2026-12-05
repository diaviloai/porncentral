package com.yourname.aggregator.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface PreferenceDao {

    @Query("SELECT * FROM user_preferences ORDER BY keyword ASC")
    fun observeKeywords(): Flow<List<PreferenceEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertKeyword(entity: PreferenceEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertKeyword(entity: PreferenceEntity)

    @Query("DELETE FROM user_preferences WHERE keyword = :keyword")
    suspend fun deleteKeyword(keyword: String)
}
