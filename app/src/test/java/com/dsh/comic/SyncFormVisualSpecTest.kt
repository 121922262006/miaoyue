package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [SyncFormVisualSpec] 纯 JVM 单测（R131，零 Robolectric、零 Android View 依赖）。 */
class SyncFormVisualSpecTest {

    @Test
    fun fieldsReturnFourOrderedRows() {
        val fields = SyncFormVisualSpec.fields()
        assertEquals(
            listOf(
                SyncFormVisualSpec.FIELD_URL,
                SyncFormVisualSpec.FIELD_USER,
                SyncFormVisualSpec.FIELD_PASS,
                SyncFormVisualSpec.FIELD_DIR,
            ),
            fields.map { it.key },
        )
        assertEquals(listOf("WebDAV 地址", "账号", "密码 / 应用密码", "子目录"), fields.map { it.label })
        assertEquals(listOf(false, false, true, false), fields.map { it.isPassword })
    }

    @Test
    fun fieldLabelsAreSingleLineAndHintsFriendly() {
        val fields = SyncFormVisualSpec.fields()
        assertTrue(fields.all { it.label.isNotBlank() && '\n' !in it.label })
        assertTrue(fields.all { it.hint.isNotBlank() && '\n' !in it.hint })
        assertTrue(fields[0].hint.contains("https://dav.jianguoyun.com/dav/"))
        assertTrue(fields[2].hint.contains("密码"))
        assertTrue(fields[3].hint.contains("miaoyue"))
    }

    @Test
    fun passwordDefaultStateIsMasked() {
        val state = SyncFormVisualSpec.passwordVisual(false)
        assertFalse(state.visible)
        assertEquals(0x81, state.inputType)
        assertEquals(R.drawable.ic_eye, state.iconRes)
        assertEquals("显示密码", state.contentDescription)
    }

    @Test
    fun passwordVisibleStateUsesVisiblePasswordFlagAndOffIcon() {
        val state = SyncFormVisualSpec.passwordVisual(true)
        assertTrue(state.visible)
        assertEquals(0x91, state.inputType)
        assertEquals(R.drawable.ic_eye_off, state.iconRes)
        assertEquals("隐藏密码", state.contentDescription)
        assertNotEquals(SyncFormVisualSpec.passwordVisual(false).iconRes, state.iconRes)
        assertEquals(0x01, state.inputType and 0x0F)
        assertEquals(0x90, state.inputType and 0x0FF0)
    }

    @Test
    fun warningsEmptyWhenPasswordReadableAndSecretSupported() {
        assertTrue(SyncFormVisualSpec.securityWarnings(false, true).isEmpty())
        assertFalse(SyncFormVisualSpec.securityNotes(true).any { it.isWarning })
    }

    @Test
    fun unreadablePasswordProducesSingleReenterWarning() {
        val warnings = SyncFormVisualSpec.securityWarnings(unreadable = true, secretSupported = true)
        assertEquals(1, warnings.size)
        assertTrue(warnings[0].isWarning)
        assertTrue(warnings[0].title.contains("解开"))
        assertTrue(warnings[0].detail.contains("重新填写"))
    }

    @Test
    fun unsupportedSecretStoreProducesPlaintextWarning() {
        val warnings = SyncFormVisualSpec.securityWarnings(unreadable = false, secretSupported = false)
        assertEquals(1, warnings.size)
        assertTrue(warnings[0].isWarning)
        assertTrue(warnings[0].detail.contains("Android 6"))
        assertTrue(warnings[0].detail.contains("明文") || warnings[0].title.contains("明文"))

        val both = SyncFormVisualSpec.securityWarnings(unreadable = true, secretSupported = false)
        assertEquals(2, both.size)
        assertTrue(both.all { it.isWarning })
    }

    @Test
    fun securityNotesKeepAllFourCoreSafetyTopics() {
        val notes = SyncFormVisualSpec.securityNotes(secretSupported = true)
        assertEquals(4, notes.size)
        assertEquals(4, notes.map { it.title }.distinct().size)
        assertFalse(notes.any { it.isWarning })
        val joined = notes.joinToString(" ") { "${it.title} ${it.detail}" }
        assertTrue(joined.contains("http://"))
        assertTrue(joined.contains("https"))
        assertTrue(joined.contains("公网"))
        assertTrue(joined.contains("192.168.x.x") && joined.contains("10.x.x.x"))
        assertTrue(joined.contains("事先") && joined.contains("miaoyue"))
        assertTrue(joined.contains("加密存储") && joined.contains("备份"))
    }

    @Test
    fun securityNotesAdaptStorageCopyWhenEncryptionUnavailable() {
        val normal = SyncFormVisualSpec.securityNotes(secretSupported = true)
        val limited = SyncFormVisualSpec.securityNotes(secretSupported = false)
        assertEquals(normal.take(3), limited.take(3))
        assertEquals(4, limited.size)
        assertNotEquals(normal.last(), limited.last())
        assertTrue(limited.last().detail.contains("明文") && limited.last().detail.contains("备份"))
        assertFalse(limited.last().detail.contains("加密存储，"))
    }

    @Test
    fun urlErrorNullWhenUrlAndCleartextChecksPass() {
        assertEquals(null, SyncFormVisualSpec.urlError("https://dav.example.com/dav/", null, null))
        assertEquals(null, SyncFormVisualSpec.urlError("http://192.168.1.8:5244/dav/", null, null))
    }

    @Test
    fun urlErrorPrioritizesValidateErrorOverCleartextHint() {
        assertEquals(
            "地址缺少主机名",
            SyncFormVisualSpec.urlError("https://", "  地址缺少主机名  ", "公网明文提示"),
        )
    }

    @Test
    fun urlErrorUsesCleartextHintWhenValidateErrorNullOrBlank() {
        assertEquals("公网 http 风险提示", SyncFormVisualSpec.urlError("http://example.com/dav", null, "公网 http 风险提示"))
        assertEquals("公网 http 风险提示", SyncFormVisualSpec.urlError("http://example.com/dav", " \n ", "  公网 http 风险提示\n"))
    }

    @Test
    fun urlErrorIgnoresBlankCleartextHint() {
        assertEquals(null, SyncFormVisualSpec.urlError("https://dav.example.com/", " ", ""))
        assertEquals(null, SyncFormVisualSpec.urlError("https://dav.example.com/", null, "\t  \n"))
    }

    @Test
    fun urlErrorFallsBackToEmptyMessageForBlankRawUrl() {
        assertEquals("WebDAV 地址不能为空", SyncFormVisualSpec.urlError("", null, null))
        assertEquals("WebDAV 地址不能为空", SyncFormVisualSpec.urlError("  \t", "  ", null))
    }

    @Test
    fun urlErrorKeepsExplicitValidateErrorBeforeBlankUrlFallback() {
        assertEquals("明确格式错误", SyncFormVisualSpec.urlError("   ", "明确格式错误", null))
    }

    @Test
    fun urlErrorPreservesMultilineCleartextHintBody() {
        val msg = "第一行明文警告\n第二行局域网说明"
        assertEquals(msg, SyncFormVisualSpec.urlError("http://example.com", null, msg))
    }

    @Test
    fun visualTokensStayInExpectedRanges() {
        assertEquals(14, SyncFormVisualSpec.FIELD_CARD_RADIUS_DP)
        assertTrue(SyncFormVisualSpec.INPUT_SP in 14f..15f)
        assertEquals(12f, SyncFormVisualSpec.NOTE_SP)
        assertEquals(12f, SyncFormVisualSpec.LABEL_SP)
        assertTrue(SyncFormVisualSpec.EYE_BUTTON_DP >= 40)
        assertEquals("miaoyue", SyncFormVisualSpec.DEFAULT_DIR)
    }
}
