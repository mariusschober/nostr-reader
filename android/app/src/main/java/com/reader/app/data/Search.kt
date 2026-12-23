package com.reader.app.data

import androidx.room.Dao
import androidx.room.RawQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

/** One ranked search hit. Field names must match the SELECT aliases below. */
data class SearchRow(
  val documentId: String,
  val title: String,
  val sourceType: String,
  val sourceName: String?,
  val sourceUrl: String?,
  val wordCount: Int,
  val list: String,
  val progressFraction: Float,
  val createdAt: Long,
  val rank: Double,
  val titleHit: Boolean,
  val bodySnippet: String?,
)

@Dao
interface SearchDao {
  @RawQuery(observedEntities = [DocumentEntity::class, DocumentContentEntity::class, DocumentLabelEntity::class, LabelEntity::class])
  fun rows(query: SupportSQLiteQuery): Flow<List<SearchRow>>
}
