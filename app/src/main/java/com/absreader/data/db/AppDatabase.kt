package com.absreader.data.db

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters

class Converters {
    @TypeConverter fun fromType(type: AnnotationType): String = type.name
    @TypeConverter fun toType(value: String): AnnotationType = AnnotationType.valueOf(value)
}

@Database(
    entities = [
        AccountEntity::class, BookEntity::class, ProgressEntity::class,
        AnnotationEntity::class, ReadingSessionEntity::class, TrackerLinkEntity::class,
        ListeningEntity::class, AudioDownloadEntity::class, AudioFileEntity::class, BookmarkEntity::class,
    ],
    version = 10,
    exportSchema = true,
    autoMigrations = [
        AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4),
        AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6), AutoMigration(from = 6, to = 7),
        AutoMigration(from = 7, to = 8), AutoMigration(from = 8, to = 9), AutoMigration(from = 9, to = 10),
    ],
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun accountDao(): AccountDao
    abstract fun bookDao(): BookDao
    abstract fun progressDao(): ProgressDao
    abstract fun annotationDao(): AnnotationDao
    abstract fun readingSessionDao(): ReadingSessionDao
    abstract fun trackerLinkDao(): TrackerLinkDao
    abstract fun listeningDao(): ListeningDao
    abstract fun audioDownloadDao(): AudioDownloadDao
    abstract fun bookmarkDao(): BookmarkDao
}
