package com.dsh.comic

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 书架扫描快照（[ShelfSnapshot]）。
 *
 * ## 它守什么
 * 快照是"启动时先把书架画出来"的唯一数据源，所以它有两个必须成立的性质：
 * 1. **round-trip 不丢字段** —— 尤其 `uri`，因为 `Comic.key` 就是从它推出来的；
 *    key 变了等于封面缓存和阅读进度全部对不上（这是本项目踩过多次的坑）。
 * 2. **坏文件必须退化成空列表** —— 拿到空列表时调用方的行为与"没有这个功能"
 *    完全一致（走原来的整树扫描），绝不能让一份坏快照把启动搞崩。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShelfSnapshotTest {

    private fun ctx(): Context = ApplicationProvider.getApplicationContext()

    private fun comic(name: String, pages: Int = 12) = Comic(
        uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AComics/document/primary%3AComics%2F$name"),
        title = name.substringBeforeLast('.'),
        kind = Comic.Kind.ZIP,
        pageCount = pages,
        sizeBytes = 1024L * pages,
    )

    @Test
    fun roundTripKeepsEveryField() {
        val c = ctx()
        ShelfSnapshot.clear(c)
        val src = listOf(comic("a.cbz"), comic("b.zip", pages = 30))

        ShelfSnapshot.save(c, src)
        val back = ShelfSnapshot.load(c)

        assertEquals("条数必须一致", src.size, back.size)
        for (i in src.indices) {
            assertEquals("uri 必须逐字还原", src[i].uri.toString(), back[i].uri.toString())
            assertEquals("title", src[i].title, back[i].title)
            assertEquals("kind", src[i].kind, back[i].kind)
            assertEquals("pageCount", src[i].pageCount, back[i].pageCount)
            assertEquals("sizeBytes", src[i].sizeBytes, back[i].sizeBytes)
            // ★ 最关键的一条：key 是封面缓存与阅读进度的锚点
            assertEquals("key 必须与扫描结果一致", src[i].key, back[i].key)
        }
    }

    @Test
    fun missingFileYieldsEmptyList() {
        val c = ctx()
        ShelfSnapshot.clear(c)
        assertTrue("没有快照时必须是空列表", ShelfSnapshot.load(c).isEmpty())
    }

    @Test
    fun corruptFileYieldsEmptyListInsteadOfThrowing() {
        val c = ctx()
        java.io.File(c.filesDir, "shelf_snapshot.json").writeText("{ 这不是 json")
        assertTrue("坏文件必须退化成空列表", ShelfSnapshot.load(c).isEmpty())
    }

    @Test
    fun versionMismatchYieldsEmptyList() {
        val c = ctx()
        java.io.File(c.filesDir, "shelf_snapshot.json").writeText(
            """{"version":999,"items":[{"uri":"content://x/y","title":"t","kind":"ZIP"}]}"""
        )
        assertTrue("版本不符时不认这份快照", ShelfSnapshot.load(c).isEmpty())
    }

    @Test
    fun unknownKindSkipsThatEntryOnly() {
        val c = ctx()
        java.io.File(c.filesDir, "shelf_snapshot.json").writeText(
            """{"version":1,"items":[
                 {"uri":"content://x/1","title":"好的","kind":"ZIP","pageCount":3,"bytes":9},
                 {"uri":"content://x/2","title":"坏类型","kind":"MOBI"},
                 {"uri":"","title":"空uri","kind":"ZIP"}
               ]}"""
        )
        val back = ShelfSnapshot.load(c)
        assertEquals("只保留能识别的那一条", 1, back.size)
        assertEquals("好的", back[0].title)
    }

    @Test
    fun saveOverwritesPreviousSnapshot() {
        val c = ctx()
        ShelfSnapshot.save(c, listOf(comic("old.cbz")))
        ShelfSnapshot.save(c, listOf(comic("new1.cbz"), comic("new2.cbz")))
        val back = ShelfSnapshot.load(c)
        assertEquals("旧内容必须被整体替换（不是追加）", 2, back.size)
        assertEquals("new1", back[0].title)
    }
}
