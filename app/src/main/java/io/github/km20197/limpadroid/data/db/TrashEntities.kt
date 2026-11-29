package io.github.km20197.limpadroid.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
  tableName = "operation_history",
  indices = [
    Index(value = ["timestamp"]),
  ],
)
data class OperationHistoryEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0L,
  val operationType: String,
  val category: String?,
  val itemCount: Int,
  val totalBytes: Long,
  val timestamp: Long,
  val detail: String? = null,
)
