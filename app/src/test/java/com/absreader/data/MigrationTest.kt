package com.absreader.data

import android.app.Application
import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.absreader.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java)

    @Test fun `v1 to v2 keeps data and adds annotation tables`() {
        helper.createDatabase(DB, 1).use { db ->
            db.execSQL(
                """INSERT INTO progress (accountId, itemId, locatorJson, progress, ebookLocation, isFinished,
                   localUpdatedAt, remoteUpdatedAt, dirty) VALUES ('a', 'i', NULL, 0.5, 'epubcfi(/6/4!/4)', 0, 1, 2, 1)"""
            )
        }
        helper.runMigrationsAndValidate(DB, 2, true).use { db ->
            db.query("SELECT progress, dirty FROM progress WHERE itemId = 'i'").use { c ->
                c.moveToFirst()
                assertEquals(0.5, c.getDouble(0), 0.0)
                assertEquals(1, c.getInt(1))
            }
            db.execSQL(
                """INSERT INTO annotations (accountId, itemId, type, locatorJson, progression, createdAt, updatedAt)
                   VALUES ('a', 'i', 'Highlight', '{}', 0.1, 1, 1)"""
            )
            db.query("SELECT COUNT(*) FROM reading_sessions").use { c -> c.moveToFirst(); assertEquals(0, c.getInt(0)) }
        }
    }

    private companion object {
        const val DB = "migration-test"
    }
}
