package com.uoai.core.database

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        RegisteredClientEntity::class, ClientCredentialEntity::class, InferenceRequestEntity::class,
        ModelEntity::class, PluginEntity::class, PluginToolEntity::class, PermissionEntity::class, AuditLogEntity::class,
        ChatSessionEntity::class, ChatMessageEntity::class,
    ],
    version = 2,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun clientDao(): ClientDao
    abstract fun credentialDao(): CredentialDao
    abstract fun requestDao(): InferenceRequestDao
    abstract fun auditDao(): AuditDao
    abstract fun modelDao(): ModelDao
    abstract fun pluginDao(): PluginDao
    abstract fun permissionDao(): PermissionDao
    abstract fun chatDao(): ChatDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `chat_sessions` (
                        `id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `system_prompt` TEXT NOT NULL,
                        `model_id` TEXT,
                        `created_at` INTEGER NOT NULL,
                        `updated_at` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chat_sessions_updated_at` ON `chat_sessions` (`updated_at`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `chat_messages` (
                        `id` TEXT NOT NULL,
                        `session_id` TEXT NOT NULL,
                        `role` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        `attachments_json` TEXT,
                        `model_name` TEXT,
                        `elapsed_ms` INTEGER,
                        `tokens_per_sec` REAL,
                        `is_edited` INTEGER NOT NULL,
                        `order_index` INTEGER NOT NULL,
                        `created_at` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`session_id`) REFERENCES `chat_sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chat_messages_session_id` ON `chat_messages` (`session_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chat_messages_order_index` ON `chat_messages` (`order_index`)")
            }
        }
    }
}
