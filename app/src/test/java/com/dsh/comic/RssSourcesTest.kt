package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置 RSS 源数据一致性契约（纯 JVM，不碰网络 / 本地配置 / Context）。
 */
class RssSourcesTest {

    @Test
    fun builtinEntriesAreWellFormed() {
        assertEquals(18, RssSources.BUILTIN.size)
        for (src in RssSources.BUILTIN) {
            assertTrue("name 非空: ${src.name}", src.name.isNotBlank())
            assertTrue("url 非空: ${src.url}", src.url.isNotBlank())
            assertTrue("desc 非空: ${src.desc}", src.desc.isNotBlank())
            assertTrue(
                "url 必须是 http(s): ${src.url}",
                src.url.startsWith("http://") || src.url.startsWith("https://")
            )
            assertTrue(
                "category 属于内置分类: ${src.category}",
                RssSources.CATEGORIES.contains(src.category)
            )
            assertTrue("builtin 标记为 true", src.builtin)
            assertTrue("默认启用", src.enabled)
            assertFalse("默认未锁定", src.locked)
        }
    }

    @Test
    fun builtinUrlsAndNamesAreDistinct() {
        val urls = RssSources.BUILTIN.map { it.url }
        val names = RssSources.BUILTIN.map { it.name }
        assertEquals("url 去重", urls.size, urls.toSet().size)
        assertEquals("name 去重", names.size, names.toSet().size)
    }
}
