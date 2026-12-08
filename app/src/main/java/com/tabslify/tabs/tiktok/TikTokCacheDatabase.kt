package com.tabslify.tabs.tiktok

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.tabslify.core.logging.Log
import java.io.File

@Database(
    entities = [CachedConversation::class, CachedMessage::class],
    version = 3,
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
                INSTANCE ?: cleanup(context.applicationContext).let {
                    val app = context.applicationContext
                    val folder = File(app.cacheDir, ORDNER)
                    if (!folder.exists()) folder.mkdirs()
                    Room.databaseBuilder(
                        app,
                        TikTokCacheDatabase::class.java,
                        File(folder, DATEINAME).absolutePath
                    ).fallbackToDestructiveMigration(true).build().also { INSTANCE = it }
                }
            }

        private fun cleanup(context: Context) {
            try {
                val alt = context.getDatabasePath(DATEINAME)
                if (alt.exists()) {
                    if (!alt.delete() && alt.exists()) {
                        Log.w(TAG, "Alte Cache-Datenbank nicht löschbar")
                    }
                    val wal = File(alt.absolutePath + "-wal")
                    if (!wal.delete() && wal.exists()) {
                        Log.w(TAG, "Altes Cache-WAL nicht löschbar")
                    }
                    val shm = File(alt.absolutePath + "-shm")
                    if (!shm.delete() && shm.exists()) {
                        Log.w(TAG, "Alter Cache-SHM nicht löschbar")
                    }
                }
            } catch (error: Exception) {
                Log.w(TAG, "Alte Cache-Datenbank nicht löschbar: ${error.message}")
            }
        }
    }
}
