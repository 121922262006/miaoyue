package com.dsh.comic

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SyncEngine.fetchRemotes] 的纯 JVM 测试：远端快照拉取/解码失败要计入失败数，
 * 不再静默跳过；单条失败不影响其余快照合并。
 */
class SyncEngineFetchTest {

    private fun goodSnapshot(deviceId: String, key: String, page: Int) =
        ProgressSync.encode(
            ProgressSync.Snapshot(
                deviceId = deviceId,
                deviceName = "测试机",
                books = listOf(ProgressSync.BookProgress(key = key, title = "书", page = page, at = 1000L)),
            )
        )

    @Test
    fun mixedGoodBadAndNullCountedCorrectly() = runBlocking {
        val good = goodSnapshot("devA", "bookA.cbz", 5)
        val names = listOf("progress-devA.json", "progress-devB.json", "progress-devC.json")
        val fetched = SyncEngine.fetchRemotes(names, myFile = "progress-me.json") { n ->
            when (n) {
                "progress-devA.json" -> good
                "progress-devB.json" -> null // 拉取失败（非 200/超时）
                else -> "{not a json" // JSON 损坏
            }
        }

        assertEquals("只有 devA 解码成功", 1, fetched.downloaded)
        assertEquals("devB 拉取失败 + devC 解码失败", 2, fetched.failed)
        assertEquals(1, fetched.remotes.size)
        assertEquals("devA", fetched.remotes.single().deviceId)
        assertEquals("bookA.cbz", fetched.remotes.single().books.single().key)
    }

    @Test
    fun blankSnapshotTextCountsAsFailed() = runBlocking {
        val fetched = SyncEngine.fetchRemotes(
            listOf("progress-devA.json"),
            myFile = "progress-me.json",
        ) { "   " }

        assertEquals(0, fetched.downloaded)
        assertEquals(1, fetched.failed)
        assertTrue(fetched.remotes.isEmpty())
    }

    @Test
    fun ownFileAndNonSnapshotNamesAreIgnoredWithoutCounting() = runBlocking {
        val fetched = SyncEngine.fetchRemotes(
            listOf(
                "progress-me.json", // 本机文件
                "cover.jpg", // 非快照
                "notes.txt", // 非快照
            ),
            myFile = "progress-me.json",
        ) { error("不该被调用") }

        assertEquals(0, fetched.downloaded)
        assertEquals(0, fetched.failed)
        assertTrue(fetched.remotes.isEmpty())
    }

    @Test
    fun allGoodSnapshotsHaveZeroFailure() = runBlocking {
        val fetched = SyncEngine.fetchRemotes(
            listOf("progress-devA.json", "progress-devB.json"),
            myFile = "progress-me.json",
        ) { n -> goodSnapshot(n, "k.cbz", 3) }

        assertEquals(2, fetched.downloaded)
        assertEquals(0, fetched.failed)
        assertEquals(2, fetched.remotes.size)
    }

    @Test
    fun summaryReportsFailedDeviceCount() {
        val withFail = SyncEngine.Result(downloaded = 1, failedRemote = 2)
        assertTrue(withFail.summary().contains("2 台设备快照未读取"))

        val clean = SyncEngine.Result(downloaded = 1)
        assertTrue("无失败时摘要不带未读取后缀", !clean.summary().contains("快照未读取"))
    }

    @Test
    fun summaryListsRemoteLocalConflictFutureSuffixes() {
        val conflict = ProgressSync.Conflict(
            key = "k.cbz", title = "书", localPage = 3, localAt = 1000L,
            remotePage = 5, remoteAt = 2000L, remoteWon = true,
        )
        val r = SyncEngine.Result(
            uploaded = 3, downloaded = 2,
            remoteWon = 1, remoteOnly = 1, localKept = 2,
            conflicts = listOf(conflict), skippedFuture = 1, failedRemote = 0,
        )
        val s = r.summary()
        assertTrue(s.contains("上传 3 条"))
        assertTrue(s.contains("读到 2 台设备"))
        assertTrue(s.contains("采用远端 2 条"))
        assertTrue(s.contains("保留本地 2 条"))
        assertTrue(s.contains("冲突 1 条"))
        assertTrue(s.contains("忽略未来时间戳 1 条"))
    }

    @Test
    fun summaryLockedHidesCountsAndOnlyShowsConflicts() {
        val empty = SyncEngine.Result(uploaded = 5, downloaded = 3)
        assertEquals("同步完成", empty.summaryLocked())

        val one = SyncEngine.Result(
            uploaded = 5, downloaded = 3,
            remoteWon = 2, localKept = 1, skippedFuture = 1,
            conflicts = listOf(
                ProgressSync.Conflict("k.cbz", "书", 3, 1000L, 5, 2000L, true),
            ),
        )
        val locked = one.summaryLocked()
        assertEquals("同步完成 · 冲突 1 条", locked)
        assertFalse(locked.contains("上传"))
        assertFalse(locked.contains("读到"))
        assertFalse(locked.contains("采用远端"))
        assertFalse(locked.contains("保留本地"))
        assertFalse(locked.contains("忽略未来"))
    }
}
