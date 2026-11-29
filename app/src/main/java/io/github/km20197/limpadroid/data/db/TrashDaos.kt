package io.github.km20197.limpadroid.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface OperationHistoryDao {
  @Query("SELECT * FROM operation_history ORDER BY timestamp DESC, id DESC LIMIT :limit")
  fun observeRecent(limit: Int = 200): Flow<List<OperationHistoryEntity>>

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insert(record: OperationHistoryEntity): Long
}
