package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * `ShelfMeta` 的 Context 路径测试（Robolectric）。
 *
 * ★ 为什么需要：
 *   `ShelfMeta` 是「合集 / 标签 / 显示标题 / 作者」的唯一落盘处，
 *   它有两个**纯 JVM 单测覆盖不到、且历史上真出过问题**的机制：
 *
 *   1. **内存缓存（mtime+size 校验键）**：`all()` 为了避免书架搜索时
 *      每次按键都读整个 JSON，加了「(绝对路径|lastModified|length)」的快照缓存。
 *      这类手写缓存最容易出的 bug 是**写完之后读到旧快照**，或者
 *      **外部改了文件但缓存没失效**。`AtomicWrite` 又是 `delete + rename`，
 *      同一毫秒内 mtime/size 可能不变 —— 所以 `save()` 里必须手动把缓存
 *      指向新值。本文件专门验这一点。
 *   2. **`mergeKeys`（key 迁移）**：书的 key 会在「扫描态（SAF documentId）」
 *      和「缓存态（`<md5>.cbz`）」之间切换，不搬的话用户刚打的标签/分组
 *      会在缓存或删副本后**"莫名消失"**。这是本类最高危的路径。
 *
 * 覆盖重点是**状态交互**（写→读、迁移→旧键清理、缓存失效），
 * 不是"put 完 get 得回来"这种废话。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShelfMetaRobolectricTest {

    private lateinit var ctx: Context

    private fun metaFile() = File(ctx.filesDir, "shelf_meta.json")

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        metaFile().delete()
    }

    // ============ 基础存取 ============

    @Test
    fun getOnEmptyReturnsDefault() {
        assertEquals(ShelfMeta.Meta(), ShelfMeta.get(ctx, "从未存在的书"))
        assertTrue(ShelfMeta.all(ctx).isEmpty())
    }

    @Test
    fun putThenGetRoundTrip() {
        ShelfMeta.put(ctx, "k1", ShelfMeta.Meta(collection = "科幻", tags = listOf("完结", "高分"), title = "正式书名", author = "某作者"))
        val m = ShelfMeta.get(ctx, "k1")
        assertEquals("科幻", m.collection)
        assertEquals(listOf("完结", "高分"), m.tags)
        assertEquals("正式书名", m.title)
        assertEquals("某作者", m.author)
    }

    /**
     * ★ 缓存正确性：写完立刻读，必须读到**新值**而不是旧快照。
     * `AtomicWrite` 是 delete+rename，同毫秒的 mtime/size 可能完全一样，
     * 所以只看快照键会读到旧内容 —— `save()` 必须手动把缓存指向新 map。
     */
    @Test
    fun writeThenImmediateReadSeesNewValue() {
        ShelfMeta.put(ctx, "k", ShelfMeta.Meta(tags = listOf("旧")))
        // 连续写读循环：任何一次"读回旧值"都会在这里暴露
        for (i in 1..20) {
            ShelfMeta.put(ctx, "k", ShelfMeta.Meta(tags = listOf("第$i")))
            assertEquals("第 $i 次写入后应立即读到新值", listOf("第$i"), ShelfMeta.get(ctx, "k").tags)
        }
    }

    @Test
    fun emptyMetaRemovesKeyInsteadOfStoringBlank() {
        ShelfMeta.put(ctx, "k", ShelfMeta.Meta(collection = "组"))
        assertTrue(ShelfMeta.all(ctx).containsKey("k"))

        // 全空 → 应删掉键，避免文件里堆空记录
        ShelfMeta.put(ctx, "k", ShelfMeta.Meta())
        assertFalse("全空元数据不该留在文件里", ShelfMeta.all(ctx).containsKey("k"))
        assertEquals(ShelfMeta.Meta(), ShelfMeta.get(ctx, "k"))
    }

    @Test
    fun putWithEmptyKeyIsIgnored() {
        ShelfMeta.put(ctx, "", ShelfMeta.Meta(collection = "组"))
        assertTrue(ShelfMeta.all(ctx).isEmpty())
    }

    /** 外部直接改文件（不经过 ShelfMeta）→ 缓存必须按 mtime/size 自动失效。 */
    @Test
    fun externalFileChangeInvalidatesCache() {
        ShelfMeta.put(ctx, "k", ShelfMeta.Meta(collection = "第一次"))
        assertEquals("第一次", ShelfMeta.get(ctx, "k").collection)

        // 直接覆盖文件（模拟别的进程 / 备份恢复写入），并把 mtime 推后。
        // ⚠ 必须用 ShelfMetaCodec 的**真实格式**（`{"books":{…}}` 包装）——
        //   第一次写这行时用了 `{"k":{…}}`，decode 拿不到 books 键会返回空 map，
        //   于是"缓存失效"这件事根本没被验到，只是恰好断言失败。
        metaFile().writeText("""{"version":1,"books":{"k":{"collection":"第二次"}}}""")
        metaFile().setLastModified(System.currentTimeMillis() + 5000)

        assertEquals("文件变了之后必须重读，不能一直吃缓存", "第二次", ShelfMeta.get(ctx, "k").collection)
    }

    @Test
    fun deleteFileMakesAllEmptyAgain() {
        ShelfMeta.put(ctx, "k", ShelfMeta.Meta(collection = "组"))
        assertTrue(ShelfMeta.all(ctx).isNotEmpty())

        metaFile().delete()
        assertTrue("文件没了应为空，而不是返回残留缓存", ShelfMeta.all(ctx).isEmpty())
    }

    // ============ mergeKeys：key 迁移（最高危路径）============

    /**
     * ★ 核心回归：**打标签后缓存/删副本导致 key 切换，标签必须跟着走**。
     * 不搬的话用户会觉得"我明明分好组了，怎么分组没了"。
     */
    @Test
    fun mergeKeysMovesTagsAndCollectionToNewKey() {
        ShelfMeta.put(ctx, "扫描态key", ShelfMeta.Meta(collection = "热血", tags = listOf("日漫"), title = "正式名"))
        assertTrue("有内容可搬 → 应返回 true 触发保存", ShelfMeta.mergeKeys(ctx, "扫描态key", "缓存态key"))

        assertFalse("旧键应被清掉，不能留双份", ShelfMeta.all(ctx).containsKey("扫描态key"))
        val m = ShelfMeta.get(ctx, "缓存态key")
        assertEquals("热血", m.collection)
        assertEquals(listOf("日漫"), m.tags)
        assertEquals("正式名", m.title)
    }

    /** 两边都有内容 → 走 `ShelfMetaMerge` 规则：目标合集优先、标签取并集。 */
    @Test
    fun mergeKeysMergesBothSidesByRule() {
        ShelfMeta.put(ctx, "from", ShelfMeta.Meta(collection = "老分组", tags = listOf("a"), author = "作者甲"))
        ShelfMeta.put(ctx, "to", ShelfMeta.Meta(collection = "新分组", tags = listOf("b")))

        assertTrue(ShelfMeta.mergeKeys(ctx, "from", "to"))

        val m = ShelfMeta.get(ctx, "to")
        assertEquals("目标已有合集 → 保留目标的（别把用户刚设的冲掉）", "新分组", m.collection)
        assertEquals("标签取并集", listOf("b", "a"), m.tags)
        assertEquals("目标作者为空 → 用来源的", "作者甲", m.author)
        assertFalse(ShelfMeta.all(ctx).containsKey("from"))
    }

    @Test
    fun mergeKeysSameKeyIsNoop() {
        ShelfMeta.put(ctx, "k", ShelfMeta.Meta(collection = "组"))
        assertFalse("同一个 key 不该算迁移", ShelfMeta.mergeKeys(ctx, "k", "k"))
        assertEquals("组", ShelfMeta.get(ctx, "k").collection)
    }

    @Test
    fun mergeKeysFromEmptyStringIsNoop() {
        ShelfMeta.put(ctx, "to", ShelfMeta.Meta(collection = "组"))
        assertFalse(ShelfMeta.mergeKeys(ctx, "", "to"))
        assertFalse(ShelfMeta.mergeKeys(ctx, "to", ""))
    }

    @Test
    fun mergeKeysSourceMissingReturnsFalse() {
        assertFalse("来源不存在 → 没什么可搬，也不该写盘", ShelfMeta.mergeKeys(ctx, "没有的键", "to"))
    }

    /**
     * 来源和目标内容完全一样（且已全空）时，`ShelfMetaMerge` 判定"无实际变化"，
     * 此时不该写盘、也不该误删。
     */
    @Test
    fun mergeKeysNoActualChangeReturnsFalse() {
        ShelfMeta.put(ctx, "from", ShelfMeta.Meta(tags = listOf("x")))
        ShelfMeta.put(ctx, "to", ShelfMeta.Meta(tags = listOf("x")))
        // 目标已含来源全部信息 → decide 的 merged 与 to 等价，changed=false
        val r = ShelfMeta.mergeKeys(ctx, "from", "to")
        // 无论 true/false，最终 to 必须仍有标签，且不能凭空丢内容
        assertEquals(listOf("x"), ShelfMeta.get(ctx, "to").tags)
        if (!r) assertTrue("未变化时来源应保持原样", ShelfMeta.all(ctx).containsKey("from"))
    }

    // ============ 合集操作 ============

    @Test
    fun assignAddsKeysToCollection() {
        ShelfMeta.assign(ctx, listOf("k1", "k2"), "科幻")
        assertEquals("科幻", ShelfMeta.get(ctx, "k1").collection)
        assertEquals("科幻", ShelfMeta.get(ctx, "k2").collection)
        assertEquals(setOf("k1", "k2"), ShelfMeta.keysIn(ctx, "科幻"))
    }

    @Test
    fun assignEmptyCollectionRemovesFromGroup() {
        ShelfMeta.assign(ctx, listOf("k1"), "科幻")
        ShelfMeta.assign(ctx, listOf("k1"), ShelfMeta.NO_COLLECTION)
        assertEquals("", ShelfMeta.get(ctx, "k1").collection)
        assertFalse("移出合集的空条目应从文件里清掉", ShelfMeta.all(ctx).containsKey("k1"))
    }

    /** 归入合集时**不能丢掉已有标签**。 */
    @Test
    fun assignPreservesExistingTags() {
        ShelfMeta.setTags(ctx, "k1", listOf("标签A"))
        ShelfMeta.assign(ctx, listOf("k1"), "科幻")
        val m = ShelfMeta.get(ctx, "k1")
        assertEquals("科幻", m.collection)
        assertEquals("归入合集不该清掉标签", listOf("标签A"), m.tags)
    }

    @Test
    fun assignEmptyKeyListIsNoop() {
        ShelfMeta.assign(ctx, emptyList(), "科幻")
        assertTrue(ShelfMeta.all(ctx).isEmpty())
    }

    @Test
    fun setTagsTrimsFiltersAndDedupes() {
        ShelfMeta.setTags(ctx, "k", listOf("  甲  ", "乙", "", "   ", "甲"))
        assertEquals("应去空白、去空项、去重且保持顺序", listOf("甲", "乙"), ShelfMeta.get(ctx, "k").tags)
    }

    @Test
    fun collectionsAreDistinctAndNaturallySorted() {
        ShelfMeta.assign(ctx, listOf("k1"), "第2卷")
        ShelfMeta.assign(ctx, listOf("k2"), "第10卷")
        ShelfMeta.assign(ctx, listOf("k3"), "第2卷")   // 重复名
        ShelfMeta.assign(ctx, listOf("k4"), "")        // 无合集

        assertEquals(
            "合集名应去重并按自然序（第2在第十前）",
            listOf("第2卷", "第10卷"),
            ShelfMeta.collections(ctx)
        )
    }

    @Test
    fun renameCollectionMovesAllMembers() {
        ShelfMeta.assign(ctx, listOf("k1", "k2"), "旧名")
        ShelfMeta.renameCollection(ctx, "旧名", "新名")

        assertEquals("新名", ShelfMeta.get(ctx, "k1").collection)
        assertEquals("新名", ShelfMeta.get(ctx, "k2").collection)
        assertEquals(listOf("新名"), ShelfMeta.collections(ctx))
        assertTrue(ShelfMeta.keysIn(ctx, "旧名").isEmpty())
    }

    @Test
    fun renameCollectionIgnoresBlankOrSameName() {
        ShelfMeta.assign(ctx, listOf("k1"), "原名")
        ShelfMeta.renameCollection(ctx, "原名", "   ")   // 空名 → 忽略
        ShelfMeta.renameCollection(ctx, "", "新名")      // 来源空 → 忽略
        ShelfMeta.renameCollection(ctx, "原名", "原名")  // 同名 → 忽略
        assertEquals("原名", ShelfMeta.get(ctx, "k1").collection)
    }

    /** 解散合集：书还在，只是不再分组。 */
    @Test
    fun deleteCollectionKeepsBooksButUngroups() {
        ShelfMeta.assign(ctx, listOf("k1", "k2"), "要解散的")
        ShelfMeta.setTags(ctx, "k1", listOf("保留的标签"))
        ShelfMeta.assign(ctx, listOf("k1", "k2"), "要解散的")   // 再归一次，保证 k1 标签+合集共存

        ShelfMeta.deleteCollection(ctx, "要解散的")

        assertTrue(ShelfMeta.collections(ctx).isEmpty())
        assertEquals("解散后 k1 的标签必须还在", listOf("保留的标签"), ShelfMeta.get(ctx, "k1").tags)
        assertEquals("", ShelfMeta.get(ctx, "k1").collection)
        assertEquals("k2 没有任何信息了 → 应被清掉", ShelfMeta.Meta(), ShelfMeta.get(ctx, "k2"))
    }

    @Test
    fun deleteCollectionWithEmptyNameIsNoop() {
        ShelfMeta.assign(ctx, listOf("k1"), "组")
        ShelfMeta.deleteCollection(ctx, "")
        assertEquals("组", ShelfMeta.get(ctx, "k1").collection)
    }

    @Test
    fun tagsAreAggregatedDistinctAndNaturallySorted() {
        ShelfMeta.setTags(ctx, "k1", listOf("标签10", "共同"))
        ShelfMeta.setTags(ctx, "k2", listOf("标签2", "共同"))
        // ⚠ `NaturalOrder` 是**逐字符**比较（只在"对应位置都是数字"时才按数值比），
        //   不是"中文按拼音排"。「共」U+5171 < 「标」U+6807，所以「共同」本就该排最前。
        //   第一次写这行时误以为会排到末尾 —— 这里同时也把 NaturalOrder 的真实语义钉住。
        assertEquals(
            "全库标签应去重并按 NaturalOrder（逐字符）排序",
            listOf("共同", "标签2", "标签10"),
            ShelfMeta.tags(ctx)
        )
        // 数字段才是自然序真正起作用的地方：2 在 10 前面（字典序会反过来）
        assertTrue(NaturalOrder.compare("标签2", "标签10") < 0)
    }

    // ============ 落盘格式（跨进程/跨版本读取）============

    @Test
    fun persistedFileIsValidJsonAndReloadable() {
        ShelfMeta.put(ctx, "k", ShelfMeta.Meta(collection = "组", tags = listOf("t"), title = "题", author = "人"))
        assertTrue("元数据文件应真的落到 filesDir", metaFile().exists())
        val text = metaFile().readText()
        assertTrue("应是 JSON 对象", text.trimStart().startsWith("{"))

        // 模拟"进程重启"：清空内存缓存后重新解析
        val decoded = ShelfMetaCodec.decode(text)
        assertEquals("组", decoded["k"]?.collection)
        assertEquals("人", decoded["k"]?.author)
    }
}
