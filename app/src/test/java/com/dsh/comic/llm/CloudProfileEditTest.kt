package com.dsh.comic.llm

import com.dsh.comic.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云端 LLM 配置就地编辑（v0.13.459）。
 *
 * 钉住四件事：编辑替换原位不新增；Key 不回填、留空保留原 Key、输入新值才覆盖；
 * 名称留空时编辑沿用原名 / 新增走默认名；保存后选中下标保持原位。
 */
class CloudProfileEditTest {

    private val home = Prefs.CloudProfile("家里 Sakura", "http://192.168.1.5:11434/v1", "sk-old-secret", "sakura-v2")
    private val deepseek = Prefs.CloudProfile("DeepSeek", "https://api.deepseek.com/v1", "sk-ds-secret", "deepseek-chat")

    @Test
    fun prefillBackfillsFieldsButNeverKey() {
        val f = CloudProfileEdit.prefill(home)
        assertEquals("家里 Sakura", f.name)
        assertEquals("http://192.168.1.5:11434/v1", f.url)
        assertEquals("sakura-v2", f.model)
        assertEquals("Key 不能回显到输入框", "", f.keyInput)
    }

    @Test
    fun prefillForNewProfileIsEmpty() {
        val f = CloudProfileEdit.prefill(null)
        assertEquals("", f.name)
        assertEquals("", f.url)
        assertEquals("", f.model)
        assertEquals("", f.keyInput)
    }

    @Test
    fun keyHintExplainsKeepWhenEditing() {
        assertTrue(CloudProfileEdit.keyHint(true).contains("留空保持原 Key 不变"))
        assertFalse(CloudProfileEdit.keyHint(false).contains("保持原 Key"))
        assertTrue(CloudProfileEdit.keyHint(false).contains("自建端点可留空"))
    }

    @Test
    fun blankKeyKeepsExistingKey() {
        assertEquals("sk-old-secret", CloudProfileEdit.resolveKey(home, "   "))
        assertEquals("sk-old-secret", CloudProfileEdit.resolveKey(home, ""))
    }

    @Test
    fun newKeyOverridesExistingKey() {
        assertEquals("sk-new", CloudProfileEdit.resolveKey(home, "  sk-new "))
    }

    @Test
    fun newProfileWithBlankKeyHasEmptyKey() {
        assertEquals("", CloudProfileEdit.resolveKey(null, ""))
    }

    @Test
    fun editingReplacesInPlaceInsteadOfAppending() {
        val list = listOf(home, deepseek)
        val updated = CloudProfileEdit.apply(
            list,
            editIndex = 1,
            form = CloudProfileEdit.Form("DeepSeek 新", " https://new.example/v1 ", "", "deepseek-reasoner"),
        )
        assertEquals("编辑后条数不变", 2, updated.size)
        assertEquals("第 0 条不受影响", home, updated[0])
        assertEquals("DeepSeek 新", updated[1].name)
        assertEquals("https://new.example/v1", updated[1].url)
        assertEquals("模型名更新", "deepseek-reasoner", updated[1].model)
        assertEquals("留空 Key 保留原 Key", "sk-ds-secret", updated[1].key)
    }

    @Test
    fun editingWithNewKeyReplacesKey() {
        val updated = CloudProfileEdit.apply(
            listOf(home),
            editIndex = 0,
            form = CloudProfileEdit.Form(home.name, home.url, " sk-rotated ", home.model),
        )
        assertEquals("sk-rotated", updated[0].key)
    }

    @Test
    fun blankNameWhileEditingKeepsOriginalName() {
        val updated = CloudProfileEdit.apply(
            listOf(home),
            editIndex = 0,
            form = CloudProfileEdit.Form("  ", home.url, "", home.model),
        )
        assertEquals("家里 Sakura", updated[0].name)
    }

    @Test
    fun addingNewProfileAppendsAndDefaultsName() {
        val updated = CloudProfileEdit.apply(
            listOf(home, deepseek),
            editIndex = null,
            form = CloudProfileEdit.Form("", "https://x/v1", "sk-new", "m1"),
        )
        assertEquals(3, updated.size)
        assertEquals("配置 3", updated[2].name)
        assertEquals("sk-new", updated[2].key)
    }

    @Test
    fun outOfRangeEditIndexFallsBackToAppend() {
        val updated = CloudProfileEdit.apply(
            listOf(home),
            editIndex = 5,
            form = CloudProfileEdit.Form("新", "https://x/v1", "", "m"),
        )
        assertEquals(2, updated.size)
        assertEquals("新", updated[1].name)
        assertEquals("", updated[1].key)
    }

    @Test
    fun targetIndexKeepsEditedPositionOrPicksLastOnAdd() {
        assertEquals(1, CloudProfileEdit.targetIndex(2, 1, 2))
        assertEquals(2, CloudProfileEdit.targetIndex(2, null, 3))
        assertEquals("越界按新增处理", 2, CloudProfileEdit.targetIndex(2, 4, 3))
    }
}