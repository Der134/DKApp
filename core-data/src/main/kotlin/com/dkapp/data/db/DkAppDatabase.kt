package com.dkapp.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        SessionEntity::class,
        UtteranceEntity::class,
        SpeakerEntity::class,
        PinnedEntityRecord::class,
        GlossaryTermEntity::class,
        QuickPhraseEntity::class,
        WordbookEntryEntity::class,
        DictSearchHistoryEntity::class,
        UtteranceEmbeddingEntity::class
    ],
    version = 4,
    exportSchema = false
)
abstract class DkAppDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun utteranceDao(): UtteranceDao
    abstract fun speakerDao(): SpeakerDao
    abstract fun pinnedEntityDao(): PinnedEntityDao
    abstract fun glossaryDao(): GlossaryDao
    abstract fun quickPhraseDao(): QuickPhraseDao
    abstract fun wordbookDao(): WordbookDao
    abstract fun dictHistoryDao(): DictHistoryDao
    abstract fun utteranceEmbeddingDao(): UtteranceEmbeddingDao

    companion object {
        @Volatile
        private var instance: DkAppDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN sourceLang TEXT NOT NULL DEFAULT 'da'")
                db.execSQL("ALTER TABLE sessions ADD COLUMN targetLang TEXT NOT NULL DEFAULT 'zh'")
                db.execSQL("ALTER TABLE sessions ADD COLUMN isRefinedBy7b INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE utterances ADD COLUMN refinedTranslation TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * 无损升级 v2 -> v3：新增生词本与查词历史表。
         * 严格移除多余 SQL DEFAULT（与 Kotlin @Entity 无 @ColumnInfo(defaultValue) 对齐），保障 Room Schema 校验零异常。
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `wordbook_entries` (
                        `id` TEXT NOT NULL,
                        `entryId` INTEGER NOT NULL,
                        `lang` TEXT NOT NULL,
                        `lemma` TEXT NOT NULL,
                        `pos` TEXT NOT NULL,
                        `gender` TEXT,
                        `ipa` TEXT,
                        `zhSummary` TEXT NOT NULL,
                        `enSummary` TEXT NOT NULL,
                        `contextTranslation` TEXT NOT NULL,
                        `exampleTranslationsJson` TEXT NOT NULL,
                        `sourceSessionId` TEXT,
                        `sourceUtteranceId` TEXT,
                        `sourceStartMs` INTEGER NOT NULL,
                        `sourceEndMs` INTEGER NOT NULL,
                        `sourceSentence` TEXT NOT NULL,
                        `masteryState` INTEGER NOT NULL,
                        `intervalDays` REAL NOT NULL,
                        `easeFactor` REAL NOT NULL,
                        `reviewCount` INTEGER NOT NULL,
                        `lastReviewedAtMs` INTEGER NOT NULL,
                        `nextReviewAtMs` INTEGER NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_wordbook_entries_lang_lemma` ON `wordbook_entries` (`lang`, `lemma`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_wordbook_entries_nextReviewAtMs` ON `wordbook_entries` (`nextReviewAtMs`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_wordbook_entries_sourceSessionId` ON `wordbook_entries` (`sourceSessionId`)"
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `dict_search_history` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `lemma` TEXT NOT NULL,
                        `lang` TEXT NOT NULL,
                        `entryId` INTEGER NOT NULL,
                        `summary` TEXT NOT NULL,
                        `queriedAtMs` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_dict_search_history_lang_lemma` ON `dict_search_history` (`lang`, `lemma`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_dict_search_history_queriedAtMs` ON `dict_search_history` (`queriedAtMs`)"
                )
            }
        }

        /**
         * 无损升级 v3 -> v4：新增历史语句语义向量表 utterance_embeddings（严格零 SQL DEFAULT，级联删除对齐 sessions）。
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `utterance_embeddings` (
                        `utteranceId` TEXT NOT NULL,
                        `sessionId` TEXT NOT NULL,
                        `dim` INTEGER NOT NULL,
                        `quantVec` BLOB NOT NULL,
                        `textHash` TEXT NOT NULL,
                        `updatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`utteranceId`),
                        FOREIGN KEY(`sessionId`) REFERENCES `sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_utterance_embeddings_sessionId` ON `utterance_embeddings` (`sessionId`)"
                )
            }
        }

        fun getInstance(context: Context): DkAppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    DkAppDatabase::class.java,
                    "dkapp_offline.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
