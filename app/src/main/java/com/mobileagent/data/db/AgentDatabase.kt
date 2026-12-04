package com.mobileagent.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ConversationEntity::class,
        MessageEntity::class,
        SkillEntity::class,
        McpServerEntity::class,
        QueuedMessageEntity::class,
    ],
    version = 9,
    exportSchema = false,
)
abstract class AgentDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun messageDao(): MessageDao
    abstract fun skillDao(): SkillDao
    abstract fun mcpServerDao(): McpServerDao
    abstract fun queuedMessageDao(): QueuedMessageDao

    companion object {
        /** v1 → v2：新增会话标题/摘要字段、消息 token 用量字段、技能表、MCP 表。 */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversations ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE conversations ADD COLUMN summary TEXT")
                db.execSQL(
                    "ALTER TABLE conversations ADD COLUMN summaryUpToMessageId INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL("ALTER TABLE messages ADD COLUMN promptTokens INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN completionTokens INTEGER")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `skills` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, `description` TEXT NOT NULL, " +
                        "`content` TEXT NOT NULL, `enabled` INTEGER NOT NULL, " +
                        "`builtin` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `mcp_servers` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, `url` TEXT NOT NULL, `headersJson` TEXT, " +
                        "`enabled` INTEGER NOT NULL, `allowPrivate` INTEGER NOT NULL DEFAULT 0, " +
                        "`statusText` TEXT, `toolsJson` TEXT, " +
                        "`toolCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastSyncAt` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL)",
                )
            }
        }

        /** v2 → v3：会话工作区与模式、消息图片附件。 */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversations ADD COLUMN workspacePath TEXT")
                db.execSQL("ALTER TABLE conversations ADD COLUMN mode TEXT NOT NULL DEFAULT 'default'")
                db.execSQL("ALTER TABLE messages ADD COLUMN attachmentsJson TEXT")
            }
        }

        /** v3 → v4：消息思考链（模型的 reasoning 内容，仅本地展示，不回传模型）。 */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN thinking TEXT")
            }
        }

        /** v4 → v5：缓存命中 token 与计费模型快照（成本统计面板用）。 */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN cachedTokens INTEGER")
                db.execSQL("ALTER TABLE messages ADD COLUMN modelId TEXT")
            }
        }

        /** v5 → v6：会话级模型覆盖 + 排队消息落库（P1-9，防进程死亡丢失）。 */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversations ADD COLUMN modelOverride TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `queued_messages` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`conversationId` INTEGER NOT NULL, `text` TEXT NOT NULL, " +
                        "`attachmentsJson` TEXT, `createdAt` INTEGER NOT NULL)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_queued_messages_conversationId` " +
                        "ON `queued_messages` (`conversationId`)",
                )
            }
        }
        /** v6 → v7：协议私有状态（Anthropic thinking 块原样回放，修"开思考+工具必 400"）。 */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN providerStateJson TEXT")
            }
        }

        /** v7 → v8：用量统计按 createdAt 过滤（近 7 天/按模型）之前是全表扫描。 */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_createdAt` ON `messages` (`createdAt`)")
            }
        }
        /** v8 → v9：话题级执行深度（每个话题记住自己的快速/标准/专家/自动，互不影响）。 */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE conversations ADD COLUMN agentLevel TEXT")
            }
        }
    }
}
