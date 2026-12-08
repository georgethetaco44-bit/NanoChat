package dev.nanochat.data

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ConversationEntity::class,
        MessageEntity::class,
        AttachmentEntity::class,
        MessageFtsEntity::class,
        ProjectEntity::class,
        ProjectSourceEntity::class,
        CodeWorkspaceEntity::class,
    ],
    version = 7,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3, spec = ChatDatabase.Migration2To3Spec::class),
        AutoMigration(from = 3, to = 4),
        AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6),
        AutoMigration(from = 6, to = 7),
    ],
)
abstract class ChatDatabase : RoomDatabase() {
    abstract fun dao(): ChatDao
    abstract fun projectDao(): ProjectDao
    abstract fun codeWorkspaceDao(): CodeWorkspaceDao

    fun rebuildFts() {
        openHelper.writableDatabase.execSQL("INSERT INTO messages_fts(messages_fts) VALUES('rebuild')")
    }

    class Migration2To3Spec : AutoMigrationSpec {
        override fun onPostMigrate(db: SupportSQLiteDatabase) {
            db.execSQL("INSERT INTO messages_fts(messages_fts) VALUES('rebuild')")
        }
    }

    companion object {
        fun create(context: Context) =
            Room.databaseBuilder(context, ChatDatabase::class.java, "nanochat.db").build()
    }
}
