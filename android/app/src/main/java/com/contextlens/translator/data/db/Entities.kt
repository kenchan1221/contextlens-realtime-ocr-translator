package com.contextlens.translator.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "sessions",
    indices = [Index(value = ["artistKey"], unique = true)],
)
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val artistKey: String = UNCLASSIFIED_KEY,
    val displayName: String = "",
    val aliasesJson: String = "[]",
    val glossaryId: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    val effectiveName: String get() = displayName.ifBlank { title }

    companion object {
        const val UNCLASSIFIED_KEY = "__unclassified__"
        const val UNCLASSIFIED_NAME = "未分類"
    }
}

@Entity(
    tableName = "messages",
    indices = [
        Index(value = ["sessionId", "createdAtMs"]),
        Index(value = ["sessionId", "orderRank"]),
        Index(value = ["sessionId", "pendingBatchId", "orderRank"]),
        Index(value = ["sessionId", "sourceHash"]),
    ],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val sourceHash: String,
    val sourceText: String,
    val normalizedText: String,
    val replyToText: String = "",
    val replyToMessageId: Long? = null,
    val translation: String,
    val toneNote: String = "",
    val slangNotesJson: String = "[]",
    val routeTier: String = "standard",
    val modelUsed: String = "",
    val latencyMs: Long = 0,
    val fromCache: Boolean = false,
    val orderRank: Double = 0.0,
    val sentDate: String? = null,       // "YYYY-MM-DD" when verified by divider or user correction
    val dateConfirmed: Boolean = false, // true when anchored by a date divider or user selection
    val sentTimeMin: Int? = null,       // 0..1439 parsed from HH:mm beside bubble
    val pendingBatchId: Long? = null,   // null = official timeline; non-null = unverified pending batch
    val createdAtMs: Long,
    val pendingBeforeDate: String? = null, // exclusive upper bound, never a guessed sentDate
)

@Entity(
    tableName = "translation_cache",
    indices = [Index(value = ["lastUsedMs"])],
)
data class TranslationCacheEntity(
    @PrimaryKey val keyHash: String,
    val profileFingerprint: String,
    val sourceText: String,
    val replyToText: String = "",
    val translation: String,
    val toneNote: String = "",
    val slangNotesJson: String = "[]",
    val routeTier: String = "standard",
    val modelUsed: String = "",
    val hitCount: Int = 0,
    val createdAtMs: Long,
    val lastUsedMs: Long,
)
