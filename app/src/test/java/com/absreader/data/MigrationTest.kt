package com.absreader.data

import android.app.Application
import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.absreader.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    @Test fun `v2 to v3 keeps accounts and adds connection columns`() {
        helper.createDatabase(DB3, 2).use { db ->
            db.execSQL(
                """INSERT INTO accounts (id, serverUrl, userId, username, accessTokenEnc, refreshTokenEnc,
                   defaultLibraryId, serverVersion, createdAt) VALUES ('a', 'https://s', 'u', 'sam', 'x', NULL, NULL, '2.38.0', 1)"""
            )
        }
        helper.runMigrationsAndValidate(DB3, 3, true).use { db ->
            db.query("SELECT username, trustedCertSha256, headersEnc FROM accounts").use { c ->
                c.moveToFirst()
                assertEquals("sam", c.getString(0))
                assertTrue(c.isNull(1) && c.isNull(2))
            }
        }
    }

    @Test fun `v3 to v4 adds tracker links`() {
        helper.createDatabase(DB4, 3).close()
        helper.runMigrationsAndValidate(DB4, 4, true).use { db ->
            db.execSQL(
                """INSERT INTO tracker_links (accountId, itemId, tracker, remoteBookId, title, enabled, matchedAutomatically)
                   VALUES ('a', 'i', 'Hardcover', '427578', 'Dune', 1, 0)"""
            )
            db.query("SELECT title FROM tracker_links").use { c -> c.moveToFirst(); assertEquals("Dune", c.getString(0)) }
        }
    }

    @Test fun `v4 to v5 keeps progress and adds hide and discard flags`() {
        helper.createDatabase(DB5, 4).use { db ->
            db.execSQL(
                """INSERT INTO progress (accountId, itemId, locatorJson, progress, ebookLocation, isFinished,
                   localUpdatedAt, remoteUpdatedAt, dirty) VALUES ('a', 'i', NULL, 0.5, 'epubcfi(/6/4!/4)', 0, 1, 2, 0)"""
            )
        }
        helper.runMigrationsAndValidate(DB5, 5, true).use { db ->
            db.query("SELECT progress, hidden, discardPending FROM progress WHERE itemId = 'i'").use { c ->
                c.moveToFirst()
                assertEquals(0.5, c.getDouble(0), 0.0)
                assertEquals(0, c.getInt(1))
                assertEquals(0, c.getInt(2))
            }
        }
    }

    @Test fun `v5 to v6 keeps highlights and links and adds journal and rating queues`() {
        helper.createDatabase(DB6, 5).use { db ->
            db.execSQL(
                """INSERT INTO annotations (accountId, itemId, type, locatorJson, progression, createdAt, updatedAt, text)
                   VALUES ('a', 'i', 'Highlight', '{}', 0.1, 1, 1, 'Quote')"""
            )
            db.execSQL(
                """INSERT INTO tracker_links (accountId, itemId, tracker, remoteBookId, title, enabled, matchedAutomatically)
                   VALUES ('a', 'i', 'Hardcover', '427578', 'Dune', 1, 0)"""
            )
        }
        helper.runMigrationsAndValidate(DB6, 6, true).use { db ->
            db.query("SELECT text, journalId, journalPending FROM annotations").use { c ->
                c.moveToFirst()
                assertEquals("Quote", c.getString(0))
                assertTrue(c.isNull(1))
                assertEquals(0, c.getInt(2))
            }
            db.query("SELECT title, ratingPending, pendingRating, pendingReview, pendingReviewSpoilers FROM tracker_links").use { c ->
                c.moveToFirst()
                assertEquals("Dune", c.getString(0))
                assertEquals(0, c.getInt(1))
                assertTrue(c.isNull(2) && c.isNull(3))
                assertEquals(0, c.getInt(4))
            }
        }
    }

    @Test fun `v6 to v7 keeps links and adds listening positions and audiobook editions`() {
        helper.createDatabase(DB7, 6).use { db ->
            db.execSQL(
                """INSERT INTO tracker_links (accountId, itemId, tracker, remoteBookId, title, enabled, matchedAutomatically,
                   ratingPending, pendingReviewSpoilers) VALUES ('a', 'i', 'Hardcover', '427578', 'Dune', 1, 0, 0, 0)"""
            )
        }
        helper.runMigrationsAndValidate(DB7, 7, true).use { db ->
            db.query("SELECT title, audioEditionId, audioSeconds, audioLookupAt FROM tracker_links").use { c ->
                c.moveToFirst()
                assertEquals("Dune", c.getString(0))
                assertTrue(c.isNull(1) && c.isNull(2) && c.isNull(3))
            }
            db.execSQL(
                """INSERT INTO listening (accountId, itemId, currentTime, duration, isFinished, localUpdatedAt, remoteUpdatedAt, dirty)
                   VALUES ('a', 'i', 61.5, 3600, 0, 1, 2, 1)"""
            )
            db.query("SELECT currentTime FROM listening").use { c -> c.moveToFirst(); assertEquals(61.5, c.getDouble(0), 0.0) }
        }
    }

    @Test fun `v7 to v8 keeps listening positions and adds audiobook downloads`() {
        helper.createDatabase(DB8, 7).use { db ->
            db.execSQL(
                """INSERT INTO listening (accountId, itemId, currentTime, duration, isFinished, localUpdatedAt, remoteUpdatedAt, dirty)
                   VALUES ('a', 'i', 61.5, 3600, 0, 1, 2, 1)"""
            )
        }
        helper.runMigrationsAndValidate(DB8, 8, true).use { db ->
            db.query("SELECT currentTime, dirty FROM listening WHERE itemId = 'i'").use { c ->
                c.moveToFirst()
                assertEquals(61.5, c.getDouble(0), 0.0)
                assertEquals(1, c.getInt(1))
            }
            db.execSQL(
                """INSERT INTO audio_downloads (accountId, itemId, title, author, duration, chaptersJson, directory, totalBytes, createdAt, completedAt)
                   VALUES ('a', 'i', 'Dune', NULL, 3600, '[]', '/data/x', 1000, 1, NULL)"""
            )
            db.execSQL(
                """INSERT INTO audio_files (accountId, itemId, ino, position, startOffset, duration, mimeType, size, fileName, done)
                   VALUES ('a', 'i', '123', 0, 0, 3600, 'audio/mpeg', 1000, '001.mp3', 0)"""
            )
            db.query("SELECT d.title, f.fileName, d.completedAt FROM audio_downloads d JOIN audio_files f ON f.itemId = d.itemId").use { c ->
                c.moveToFirst()
                assertEquals("Dune", c.getString(0))
                assertEquals("001.mp3", c.getString(1))
                assertTrue(c.isNull(2))
            }
        }
    }

    @Test fun `v8 to v9 keeps downloads and adds bookmarks`() {
        helper.createDatabase(DB9, 8).use { db ->
            db.execSQL(
                """INSERT INTO listening (accountId, itemId, currentTime, duration, isFinished, localUpdatedAt, remoteUpdatedAt, dirty)
                   VALUES ('a', 'i', 61.5, 3600, 0, 1, 2, 0)"""
            )
            db.execSQL(
                """INSERT INTO audio_downloads (accountId, itemId, title, author, duration, chaptersJson, directory, totalBytes, createdAt, completedAt)
                   VALUES ('a', 'i', 'Dune', NULL, 3600, '[]', '/data/x', 1000, 1, 5)"""
            )
        }
        helper.runMigrationsAndValidate(DB9, 9, true).use { db ->
            db.query("SELECT d.title, d.completedAt, l.currentTime FROM audio_downloads d JOIN listening l ON l.itemId = d.itemId").use { c ->
                c.moveToFirst()
                assertEquals("Dune", c.getString(0))
                assertEquals(5L, c.getLong(1))
                assertEquals(61.5, c.getDouble(2), 0.0)
            }
            db.execSQL(
                """INSERT INTO bookmarks (accountId, itemId, time, title, createdAt, pending)
                   VALUES ('a', 'i', 61.0, 'The duel', 1, 'create')"""
            )
            db.execSQL(
                """INSERT INTO bookmarks (accountId, itemId, time, title, createdAt, pending)
                   VALUES ('a', 'i', 120.0, 'Synced', 2, NULL)"""
            )
            db.query("SELECT title, pending FROM bookmarks WHERE itemId = 'i' ORDER BY time").use { c ->
                c.moveToFirst()
                assertEquals("The duel", c.getString(0))
                assertEquals("create", c.getString(1))
                c.moveToNext()
                assertTrue(c.isNull(1))
            }
        }
    }

    @Test fun `v9 to v10 keeps listening positions and adds what the server had`() {
        helper.createDatabase(DB10, 9).use { db ->
            db.execSQL(
                """INSERT INTO listening (accountId, itemId, currentTime, duration, isFinished, localUpdatedAt, remoteUpdatedAt, dirty)
                   VALUES ('a', 'i', 61.5, 3600, 0, 1, 2, 1)"""
            )
        }
        helper.runMigrationsAndValidate(DB10, 10, true).use { db ->
            db.query("SELECT currentTime, dirty, serverTime, hidden FROM listening").use { c ->
                c.moveToFirst()
                assertEquals(61.5, c.getDouble(0), 0.0)
                assertEquals(1, c.getInt(1))
                assertTrue(c.isNull(2))
                assertEquals(0, c.getInt(3))
            }
        }
    }

    private companion object {
        const val DB10 = "migration-test-10"
        const val DB9 = "migration-test-9"
        const val DB8 = "migration-test-8"
        const val DB7 = "migration-test-7"
        const val DB6 = "migration-test-6"
        const val DB5 = "migration-test-5"
        const val DB4 = "migration-test-4"
        const val DB3 = "migration-test-3"
        const val DB = "migration-test"
    }
}
