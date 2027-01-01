package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R103：备份 `novels` 嵌套 `novelSchema` 版本守卫纯逻辑测试。
 *
 * 锁住：缺省键跳过、旧备份缺省/低版本放行、高于当前版本整段拒绝并给说明。
 */
class BackupNovelSchemaTest {

    @Test
    fun absentNovelsKeySkipsRegardlessOfSchema() {
        assertEquals(
            BackupNovelSchema.Action.SKIP_ABSENT,
            BackupNovelSchema.action(hasNovels = false, novelSchemaVersion = 0),
        )
        assertEquals(
            BackupNovelSchema.Action.SKIP_ABSENT,
            BackupNovelSchema.action(hasNovels = false, novelSchemaVersion = 9),
        )
    }

    @Test
    fun missingSchemaFieldTreatedAsLegacyAndApplied() {
        assertEquals(
            BackupNovelSchema.Action.APPLY,
            BackupNovelSchema.action(hasNovels = true, novelSchemaVersion = 0),
        )
    }

    @Test
    fun currentSchemaIsApplied() {
        assertEquals(
            BackupNovelSchema.Action.APPLY,
            BackupNovelSchema.action(hasNovels = true, novelSchemaVersion = BackupNovelSchema.CURRENT),
        )
    }

    @Test
    fun futureSchemaIsRejected() {
        assertEquals(
            BackupNovelSchema.Action.SKIP_TOO_NEW,
            BackupNovelSchema.action(hasNovels = true, novelSchemaVersion = BackupNovelSchema.CURRENT + 1),
        )
        assertEquals(
            BackupNovelSchema.Action.SKIP_TOO_NEW,
            BackupNovelSchema.action(hasNovels = true, novelSchemaVersion = 99),
        )
    }

    @Test
    fun negativeSchemaTreatedAsLegacy() {
        // 手改/损坏备份里的负数版本不当作未来版本，按旧格式 0 尝试解析（脏条目另有字段校验兜底）
        assertEquals(
            BackupNovelSchema.Action.APPLY,
            BackupNovelSchema.action(hasNovels = true, novelSchemaVersion = -1),
        )
        assertTrue(BackupNovelSchema.compatible(-1))
    }

    @Test
    fun compatibleMatchesBoundaries() {
        assertTrue(BackupNovelSchema.compatible(0))
        assertTrue(BackupNovelSchema.compatible(BackupNovelSchema.CURRENT))
        assertFalse(BackupNovelSchema.compatible(BackupNovelSchema.CURRENT + 1))
    }

    @Test
    fun backupConstantSharesSingleSource() {
        assertEquals(BackupNovelSchema.CURRENT, Backup.NOVEL_SCHEMA)
    }

    @Test
    fun tooNewNoteMentionsSchemaAndKeepsLocal() {
        val note = BackupNovelSchema.tooNewNote(2)
        assertTrue(note.contains("novelSchema 2"))
        assertTrue(note.contains("已跳过"))
        assertTrue(note.contains("本机小说未改动"))
    }
}
