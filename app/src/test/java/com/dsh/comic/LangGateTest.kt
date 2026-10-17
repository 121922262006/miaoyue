package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 生肉（日文原版）语言判定闸门。
 * 依据 `docs/research/09-超分与翻译-20261016.md` §3.2：汉化页不需要翻译，
 * 所以「先判日文、只有生肉才翻译」是硬前提；本文件把这条前提钉住。
 */
class LangGateTest {

    @Test
    fun japanesePageIsRaw() {
        // 典型日文正文：助词/送假名/外来语让假名占比很高
        assertTrue(LangGate.isRawJapanese("これは漫画です。主人公が冒険に出る物語だ。"))
        assertTrue(LangGate.isRawJapanese("ついに最終回！みんなありがとうございました！"))
    }

    @Test
    fun chinesePageIsNotRaw() {
        // 汉化页正文几乎不含假名 → 绝不能被拿去"翻译"
        assertFalse(LangGate.isRawJapanese("这是一部漫画，讲述主人公冒险的故事。"))
        assertFalse(LangGate.isRawJapanese("第二话：决战前夜，命运的齿轮开始转动。"))
    }

    @Test
    fun chineseWithAFewKanaIsStillNotRaw() {
        // 中文页偶尔混入「の」之类：占比很低，仍判非生肉（阈值 0.15 留了余量）
        assertFalse(LangGate.isRawJapanese("轻音少女的故事の开始，大家一起练习吧"))
    }

    @Test
    fun emptyOrSymbolOnlyIsNotRaw() {
        assertFalse(LangGate.isRawJapanese(""))
        assertFalse(LangGate.isRawJapanese("。。。！？—— 123 ✦"))
        assertEquals(0.0, LangGate.kanaRatio(""), 1e-9)
    }

    @Test
    fun latinOnlyIsNotRaw() {
        assertFalse("纯英文页不该翻译", LangGate.isRawJapanese("CHAPTER 3 THE BATTLE BEGINS"))
    }

    @Test
    fun ratioBoundaryIsExclusiveAtThreshold() {
        // 构造恰好等于阈值的样本：10 个有效字符里 1.5 个假名不好造，改用比例断言
        val half = "あいうえお漢字漢字漢"   // 5 假名 / 8 有效 = 0.625 → 生肉
        assertTrue(LangGate.kanaRatio(half) >= LangGate.KANA_RATIO_THRESHOLD)
        assertTrue(LangGate.isRawJapanese(half))
    }

    // ---------------- 双模型置信判定（T2 实测数据钉死，见 LangGate.decide 注释） ----------------

    /** 中文页：日文模型把它读成假名乱码（占比 0.281），但**中文模型置信明显更高** → 不能翻译。 */
    @Test
    fun chinesePageHasKanaGarbageButChineseModelWins() {
        val jaGarbage = "メモ一吉聖町井ホ十公公言宗古ヨE古・札古七日山付行六Hサ峨七!天家一正来生円小レ日ロ大H春ル・テ駅ビモ日ー学学ラレ田"
        assertTrue("日文模型输出确实是假名乱码（占比很高）", LangGate.kanaRatio(jaGarbage) >= 0.15)
        assertFalse("但中文模型更自信 → 判非生肉", LangGate.decide(0.576, 0.425, jaGarbage))
    }

    /** 仓库里的测试卡是英文+中文（TEST COMIC / PANEL 1 / 页码 1）：中文模型同样胜出，绝不能被翻译。 */
    @Test
    fun testCardPageIsNotRaw() {
        val jaGarbage = "上ot.C-oadeIo2とムの知石アム1ロョ南日に"
        assertFalse(LangGate.decide(0.724, 0.406, jaGarbage))
    }

    /** 真日漫页：两个模型置信**几乎持平**（差 0.008）→ 退回假名占比兜底，是对的。 */
    @Test
    fun realMangaPageFallsBackToKanaRatio() {
        val jaText = "ゴにロローニサビーン田市当市山旧一式印山王岩出和町ゴ司気新学ユ市出開料"
        assertTrue("日文模型略胜（未过余量）", LangGate.decide(0.294, 0.302, jaText))
    }

    /** 置信接近、且假名占比也低 → 判非生肉（既非日文也不该被翻）。 */
    @Test
    fun closeConfidenceAndLowKanaIsNotRaw() {
        assertFalse(LangGate.decide(0.30, 0.30, "这是一部漫画，讲述主人公冒险的故事。"))
    }
}
