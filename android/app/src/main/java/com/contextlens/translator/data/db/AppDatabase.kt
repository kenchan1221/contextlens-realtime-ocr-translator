package com.contextlens.translator.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [SessionEntity::class, MessageEntity::class, TranslationCacheEntity::class],
    version = 4,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun messageDao(): MessageDao
    abstract fun cacheDao(): CacheDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN artistKey TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE sessions ADD COLUMN displayName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE sessions ADD COLUMN aliasesJson TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE messages ADD COLUMN orderRank REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE messages ADD COLUMN sentDate TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN dateConfirmed INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN sentTimeMin INTEGER")

                // Preserve existing insertion order as initial fractional ranks
                db.execSQL("UPDATE messages SET orderRank = CAST(id AS REAL) * 1000.0")

                // Consolidate legacy mixed-artist history into one '未分類' room (user can rename/merge later)
                val now = System.currentTimeMillis()
                db.execSQL(
                    "INSERT INTO sessions (title, artistKey, displayName, aliasesJson, glossaryId, createdAtMs, updatedAtMs) " +
                        "VALUES ('未分類', '__unclassified__', '未分類', '[]', 'korean_casual_v1', $now, $now)"
                )
                db.execSQL(
                    "UPDATE messages SET sessionId = (SELECT id FROM sessions WHERE artistKey = '__unclassified__' LIMIT 1)"
                )
                db.execSQL("DELETE FROM sessions WHERE artistKey != '__unclassified__'")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_sessions_artistKey ON sessions(artistKey)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_sessionId_orderRank ON messages(sessionId, orderRank)")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN pendingBatchId INTEGER")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_messages_sessionId_pendingBatchId_orderRank " +
                        "ON messages(sessionId, pendingBatchId, orderRank)"
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN pendingBeforeDate TEXT")
            }
        }

        fun build(context: Context): AppDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                "contextlens.db",
            )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .build()
    }
}
