package com.example.data.db

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ScanProjectEntity::class,
        SpatialZoneEntity::class,
        ProjectPhotoEntity::class,
        SpatialNoteEntity::class
    ],
    version = 4,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun scanDao(): ScanDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        /** v4: projects remember their owner so the library works offline and per account. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE scan_projects ADD COLUMN ownerId TEXT NOT NULL DEFAULT ''")
            }
        }

        /** Tests only: closes the shared database so the next [getInstance] reopens it from disk. */
        @VisibleForTesting
        fun closeForTests() {
            synchronized(this) {
                INSTANCE?.close()
                INSTANCE = null
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "editor_3d_planos.db"
                )
                    .addMigrations(MIGRATION_3_4)
                    // Only pre-release schemas (v1, v2) and downgrades may be rebuilt from scratch
                    .fallbackToDestructiveMigrationFrom(true, 1, 2)
                    .fallbackToDestructiveMigrationOnDowngrade(true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
