package com.tabslify.tabs.tiktok

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.tabslify.core.logging.Log
import java.io.File

@Database(
    entities = [CachedConversation::class, CachedMessage::class],
    version = 4,
    exportSchema = false
)
abstract class TikTokCacheDatabase : RoomDatabase() {
    abstract fun conversationDao(): TikTokConversationDao
    abstract fun messageDao(): TikTokMessageDao

    companion object {
        private const val TAG = "TikTokCacheDatabase"

        @Volatile
        private var INSTANCE: TikTokCacheDatabase? = null

        private const val DATEINAME = "tiktok_cache_db"
        private const val ORDNER = "tiktok"

        fun get(context: Context): TikTokCacheDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: open(context.applicationContext).also { INSTANCE = it }
            }

        private fun open(app: Context): TikTokCacheDatabase {
            deleteAt(app.getDatabasePath(DATEINAME))
            return try {
                build(app).also { it.openHelper.writableDatabase }
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Cache-Schema unbrauchbar (${e.message}), baue neu auf")
                deleteAt(File(File(app.cacheDir, ORDNER), DATEINAME))
                build(app).also { it.openHelper.writableDatabase }
            } catch (e: SQLiteException) {
                Log.w(TAG, "Cache-Datenbank defekt (${e.message}), baue neu auf")
                deleteAt(File(File(app.cacheDir, ORDNER), DATEINAME))
                build(app).also { it.openHelper.writableDatabase }
            }
        }

        private fun build(app: Context): TikTokCacheDatabase {
            val folder = File(app.cacheDir, ORDNER)
            if (!folder.exists()) folder.mkdirs()
            return Room.databaseBuilder(
                app,
                TikTokCacheDatabase::class.java,
                File(folder, DATEINAME).absolutePath
            ).fallbackToDestructiveMigration(true).build()
        }

        private fun deleteAt(path: File) {
            val files = listOf(path, File(path.absolutePath + "-wal"), File(path.absolutePath + "-shm"))
            for (file in files) {
                try {
                    if (file.exists() && !file.delete() && file.exists()) {
                        Log.w(TAG, "Cache-Datei nicht löschbar: ${file.name}")
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "Cache-Datei nicht löschbar: ${error.message}")
                }
            }
        }
    }
}
