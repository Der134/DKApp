package com.dkapp.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DkAppMigration4To5AndroidTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        DkAppDatabase::class.java
    )

    @Test
    fun migrate4To5_preservesRowsAndValidatesSchema() {
        val dbName = "migration_4_5_test.db"
        helper.createDatabase(dbName, 4).use { db ->
            db.execSQL(
                "INSERT INTO sessions VALUES ('s1','DAILY','MIC','Legacy V4 Session',1000,2000,1000,'/tmp/s1.m4a',0,0,'[]',0,'da','zh',0)"
            )
            db.execSQL(
                "INSERT INTO utterances VALUES ('u1','s1',0,0,1000,'A','hej','hej','你好','DONE',0.9,0,0,NULL,'')"
            )
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 5, true, DkAppDatabase.MIGRATION_4_5)
        migrated.use { db ->
            db.query("SELECT title, recoveryState, deleteState FROM sessions WHERE id = 's1'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Legacy V4 Session", c.getString(0))
                assertEquals("NONE", c.getString(1))
                assertEquals("NONE", c.getString(2))
            }
            db.query("SELECT sourceLang, processingState FROM utterances WHERE id = 'u1'").use { c ->
                assertTrue(c.moveToFirst())
                assertTrue(c.isNull(0))
                assertEquals("COMMITTED", c.getString(1))
            }
        }
    }
}
