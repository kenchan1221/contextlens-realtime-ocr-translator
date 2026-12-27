package com.contextlens.translator.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

data class RoomSummary(
    val id: Long,
    val artistKey: String,
    val displayName: String,
    val title: String,
    val aliasesJson: String,
    val glossaryId: String,
    val updatedAtMs: Long,
    val messageCount: Int,
    val pendingCount: Int,
    val pendingBatchCount: Int,
    val lastTranslation: String?,
    val lastSentTimeMin: Int?,
    val lastSentDate: String?,
    val lastCreatedAtMs: Long?,
) {
    val effectiveName: String get() = displayName.ifBlank { title }
    val isUnclassified: Boolean get() = artistKey == SessionEntity.UNCLASSIFIED_KEY
}

@Dao
interface SessionDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(session: SessionEntity): Long

    @Query("SELECT * FROM sessions ORDER BY updatedAtMs DESC LIMIT 1")
    suspend fun latest(): SessionEntity?

    @Query("SELECT * FROM sessions WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): SessionEntity?

    @Query("SELECT * FROM sessions WHERE artistKey = :artistKey LIMIT 1")
    suspend fun findByArtistKey(artistKey: String): SessionEntity?

    @Query("SELECT * FROM sessions ORDER BY updatedAtMs DESC")
    suspend fun all(): List<SessionEntity>

    @Query(
        """
        SELECT
            s.id, s.artistKey, s.displayName, s.title, s.aliasesJson, s.glossaryId, s.updatedAtMs,
            (SELECT COUNT(*) FROM messages m WHERE m.sessionId = s.id AND m.pendingBatchId IS NULL) AS messageCount,
            (SELECT COUNT(*) FROM messages m WHERE m.sessionId = s.id AND m.pendingBatchId IS NOT NULL) AS pendingCount,
            (SELECT COUNT(DISTINCT m.pendingBatchId) FROM messages m WHERE m.sessionId = s.id AND m.pendingBatchId IS NOT NULL) AS pendingBatchCount,
            (SELECT m.translation FROM messages m WHERE m.sessionId = s.id AND m.pendingBatchId IS NULL AND m.translation != '' ORDER BY m.orderRank DESC, m.id DESC LIMIT 1) AS lastTranslation,
            (SELECT m.sentTimeMin FROM messages m WHERE m.sessionId = s.id AND m.pendingBatchId IS NULL ORDER BY m.orderRank DESC, m.id DESC LIMIT 1) AS lastSentTimeMin,
            (SELECT m.sentDate FROM messages m WHERE m.sessionId = s.id AND m.pendingBatchId IS NULL ORDER BY m.orderRank DESC, m.id DESC LIMIT 1) AS lastSentDate,
            (SELECT m.createdAtMs FROM messages m WHERE m.sessionId = s.id ORDER BY m.createdAtMs DESC, m.id DESC LIMIT 1) AS lastCreatedAtMs
        FROM sessions s
        WHERE (SELECT COUNT(*) FROM messages m WHERE m.sessionId = s.id) > 0
        ORDER BY s.updatedAtMs DESC, s.id DESC
        """
    )
    fun observeRoomSummaries(): Flow<List<RoomSummary>>

    @Query("UPDATE sessions SET updatedAtMs = :nowMs, glossaryId = :glossaryId WHERE id = :id")
    suspend fun touch(id: Long, nowMs: Long, glossaryId: String)

    @Query("UPDATE sessions SET updatedAtMs = :nowMs WHERE id = :id")
    suspend fun touchTime(id: Long, nowMs: Long)

    @Query("UPDATE sessions SET displayName = :newName, title = :newName WHERE id = :id")
    suspend fun rename(id: Long, newName: String)

    @Query("UPDATE sessions SET aliasesJson = :aliasesJson, updatedAtMs = :nowMs WHERE id = :id")
    suspend fun updateAliases(id: Long, aliasesJson: String, nowMs: Long)

    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM sessions")
    suspend fun clearAll()
}

@Dao
interface MessageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity): Long

    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId AND pendingBatchId IS NULL " +
            "ORDER BY orderRank DESC, id DESC LIMIT :limit"
    )
    suspend fun recentWindowDesc(sessionId: Long, limit: Int): List<MessageEntity>

    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId AND pendingBatchId IS NULL " +
            "ORDER BY COALESCE(sentDate, '9999-99-99') ASC, orderRank ASC, id ASC"
    )
    suspend fun allVerifiedAsc(sessionId: Long): List<MessageEntity>

    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId AND pendingBatchId IS NOT NULL " +
            "ORDER BY pendingBatchId ASC, orderRank ASC, id ASC"
    )
    suspend fun allPendingAsc(sessionId: Long): List<MessageEntity>

    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId AND pendingBatchId = :batchId " +
            "ORDER BY orderRank ASC, id ASC"
    )
    suspend fun pendingByBatchAsc(sessionId: Long, batchId: Long): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY orderRank ASC, id ASC")
    suspend fun allOrderedAsc(sessionId: Long): List<MessageEntity>

    @Query(
        "SELECT sessionId FROM messages WHERE sourceText IN (:texts) " +
            "GROUP BY sessionId ORDER BY COUNT(*) DESC, MAX(createdAtMs) DESC LIMIT 1"
    )
    suspend fun findSessionIdBySourceTexts(texts: List<String>): Long?

    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId AND pendingBatchId IS NULL " +
            "AND sourceText LIKE '%' || :snippet || '%' " +
            "ORDER BY orderRank DESC, id DESC LIMIT 1"
    )
    suspend fun findParentBySnippet(sessionId: Long, snippet: String): MessageEntity?

    @Query(
        """
        SELECT * FROM (
            SELECT * FROM messages WHERE sessionId = :sessionId AND pendingBatchId IS NULL
            ORDER BY COALESCE(sentDate, '9999-99-99') DESC, orderRank DESC, id DESC LIMIT :limit
        ) ORDER BY COALESCE(sentDate, '9999-99-99') ASC, orderRank ASC, id ASC
        """
    )
    fun observeSessionMessagesAsc(sessionId: Long, limit: Int = 500): Flow<List<MessageEntity>>

    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId AND pendingBatchId IS NULL " +
            "ORDER BY COALESCE(sentDate, '9999-99-99') DESC, orderRank DESC, id DESC LIMIT :limit"
    )
    fun observeSessionMessagesDesc(sessionId: Long, limit: Int = 500): Flow<List<MessageEntity>>

    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId AND pendingBatchId IS NOT NULL " +
            "ORDER BY pendingBatchId DESC, orderRank ASC, id ASC"
    )
    fun observePendingMessages(sessionId: Long): Flow<List<MessageEntity>>

    @Query("SELECT COALESCE(MAX(pendingBatchId), 0) FROM messages")
    suspend fun maxPendingBatchId(): Long

    @Query(
        "SELECT * FROM messages WHERE sessionId = :sessionId AND translation = '' " +
            "ORDER BY CASE WHEN pendingBatchId IS NULL THEN 0 ELSE 1 END, pendingBatchId ASC, orderRank ASC, id ASC"
    )
    suspend fun untranslatedBySessionAsc(sessionId: Long): List<MessageEntity>

    @Query(
        "UPDATE messages SET translation = :translation, toneNote = :toneNote, " +
            "slangNotesJson = :slangNotesJson, routeTier = :routeTier, modelUsed = :modelUsed, " +
            "latencyMs = :latencyMs, fromCache = :fromCache WHERE id = :id"
    )
    suspend fun updateTranslation(
        id: Long,
        translation: String,
        toneNote: String,
        slangNotesJson: String,
        routeTier: String,
        modelUsed: String,
        latencyMs: Long,
        fromCache: Boolean,
    )

    @Query("UPDATE messages SET orderRank = :orderRank WHERE id = :id")
    suspend fun updateRank(id: Long, orderRank: Double)

    @Query("UPDATE messages SET sentDate = :sentDate, dateConfirmed = :dateConfirmed, sentTimeMin = :sentTimeMin WHERE id = :id")
    suspend fun updateTimestamp(id: Long, sentDate: String?, dateConfirmed: Boolean, sentTimeMin: Int?)

    @Query(
        "UPDATE messages SET sourceHash = :sourceHash, sourceText = :sourceText, " +
            "normalizedText = :normalizedText WHERE id = :id"
    )
    suspend fun updateOcrConsensus(id: Long, sourceHash: String, sourceText: String, normalizedText: String)

    @Query(
        "UPDATE messages SET sentDate = :newDate, dateConfirmed = 1 " +
            "WHERE sessionId = :sessionId AND pendingBatchId IS NULL AND sentDate = :oldDate"
    )
    suspend fun reassignVerifiedDate(sessionId: Long, oldDate: String, newDate: String): Int

    @Query(
        "UPDATE messages SET pendingBatchId = NULL, pendingBeforeDate = NULL, sentDate = :sentDate, dateConfirmed = 1, " +
            "orderRank = :orderRank WHERE id = :id"
    )
    suspend fun promoteToVerified(id: Long, sentDate: String, orderRank: Double)

    @Query(
        "UPDATE messages SET pendingBeforeDate = :beforeDate WHERE sessionId = :sessionId " +
            "AND pendingBatchId = :batchId AND (pendingBeforeDate IS NULL OR pendingBeforeDate > :beforeDate)"
    )
    suspend fun constrainPendingBatch(sessionId: Long, batchId: Long, beforeDate: String)

    @Query("UPDATE messages SET pendingBatchId = :targetBatchId, orderRank = :orderRank WHERE id = :id")
    suspend fun movePendingBatch(id: Long, targetBatchId: Long, orderRank: Double)

    @Query("UPDATE messages SET sessionId = :sessionId, orderRank = :orderRank WHERE id = :id")
    suspend fun moveToSessionWithRank(id: Long, sessionId: Long, orderRank: Double)

    @Query("UPDATE messages SET sessionId = :sessionId, pendingBatchId = :batchId, orderRank = :orderRank WHERE id = :id")
    suspend fun movePendingToSession(id: Long, sessionId: Long, batchId: Long, orderRank: Double)

    @Query("DELETE FROM messages WHERE sessionId = :sessionId AND pendingBatchId = :batchId")
    suspend fun deletePendingBatch(sessionId: Long, batchId: Long)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM messages WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM messages WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: Long)

    @Query("DELETE FROM messages")
    suspend fun clearAll()
}

@Dao
interface CacheDao {
    @Query("SELECT * FROM translation_cache WHERE keyHash = :keyHash LIMIT 1")
    suspend fun get(keyHash: String): TranslationCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: TranslationCacheEntity)

    @Query("UPDATE translation_cache SET hitCount = hitCount + 1, lastUsedMs = :nowMs WHERE keyHash = :keyHash")
    suspend fun recordHit(keyHash: String, nowMs: Long)

    @Query(
        "DELETE FROM translation_cache WHERE keyHash IN (" +
            "SELECT keyHash FROM translation_cache ORDER BY lastUsedMs ASC LIMIT " +
            "MAX(0, (SELECT COUNT(*) FROM translation_cache) - :maxEntries))"
    )
    suspend fun trimTo(maxEntries: Int)

    @Query("SELECT COUNT(*) FROM translation_cache")
    suspend fun count(): Int

    @Query("DELETE FROM translation_cache")
    suspend fun clearAll()
}
