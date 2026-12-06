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
        QuickPhraseEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class DkAppDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun utteranceDao(): UtteranceDao
    abstract fun speakerDao(): SpeakerDao
    abstract fun pinnedEntityDao(): PinnedEntityDao
    abstract fun glossaryDao(): GlossaryDao
    abstract fun quickPhraseDao(): QuickPhraseDao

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

        fun getInstance(context: Context): DkAppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    DkAppDatabase::class.java,
                    "dkapp_offline.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
