package com.dsh.comic

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * 书架目录**打不开**时，[LibraryScanner.scan] 必须抛异常，不能返回空列表。
 *
 * ## 为什么这条必须有
 * "打不开"和"空文件夹"在返回值上都是一样的 0 本，但含义完全相反：
 * - 空文件夹 → 用户自己建了个空目录，没什么可说的
 * - 打不开 → 系统把持久化 URI 授权收回了（重装 / 清除数据 / 手动撤销）
 *
 * 原来实现是 `DocumentFile.fromTreeUri(...) ?: return emptyList()`，加上
 * `walk` 里 `runCatching { dir.listFiles() }.getOrNull() ?: return`，两种情况下
 * 都**静默**返回 0 本。真机实测的后果：
 *
 * > 书架显示 25 本（全是"已收进喵阅"的缓存副本），点重新扫描只弹一句
 * > 「找到 0 本漫画」，新推进 `/sdcard/Comics` 的任何文件都不出现。
 * > 现场被误判成"扫描器不认某个 cbz"，在交接文档里挂了三个轮次 ——
 * > 实际原因跟那个文件毫无关系，是目录授权早就没了。
 *
 * 所以这里锁死契约：**环境问题要抛出去**，让调用方去提示用户重新授权；
 * 只有子目录打不开才可以忽略（一个坏子目录不该毁掉整次扫描）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ComicScanTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun unreadableTreeThrowsInsteadOfLookingLikeAnEmptyFolder() {
        // 一个不存在的 provider：`DocumentFile` 能构造出来，但 exists()/listFiles()
        // 一定失败 —— 正是"URI 还在、授权没了"在代码里的样子
        val uri = Uri.parse("content://com.example.no-such-provider/tree/primary%3AComics")
        val e = assertThrows(IOException::class.java) {
            LibraryScanner.scan(ctx, uri)
        }
        assertTrue(
            "异常信息要能让用户/排查者想到授权，实际是：${e.message}",
            e.message.orEmpty().contains("授权")
        )
    }

    @Test
    fun malformedTreeUriAlsoThrows() {
        // 没有 tree 段的 URI：`DocumentFile.fromTreeUri` 会抛 IllegalArgumentException。
        // 这也是"环境问题"，同样不该伪装成"空书架"
        val uri = Uri.parse("content://com.example.no-such-provider/document/x")
        assertThrows(Exception::class.java) {
            LibraryScanner.scan(ctx, uri)
        }
    }
}
