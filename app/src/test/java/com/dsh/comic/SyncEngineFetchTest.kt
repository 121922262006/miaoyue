package com.dsh.comic

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
}
