package com.dsh.comic.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 译文质量闸门「第二轮」回归测试：从『是不是中文』推进到『能不能读』。
 *
 * 样本全部来自 2026-11-10 真机截图（`3948727-[fu-ta] SUCCUDOKI!` 第 16/17 页）：
 * 译文里挂着 `>`、中文标点后凭空冒出 `5`、模型复述 prompt 段标题。
 * 这些原本都会通过闸门落进缓存，变成「重翻也去不掉的永久噪声」。
 *
 * 与 `TranslateGlossaryTest` 的分工：那边钉「回声/占位符/假名」的老口径，
 * 这边钉新判据与 [TranslationQuality.repair] 的组合行为，两边都不许互相误杀。
 */
class TranslationQualityTest {

    /** 组合口径：先无损修复，再判坏。调用方（sanitize）就是这么用的。 */
    private fun acceptable(ja: String, rawZh: String): Boolean =
        !TranslationQuality.broken(ja, TranslationQuality.repair(rawZh))

    @Test
    fun `截图样本 结尾装饰符被修掉后可以放行`() {
        assertEquals("笨拙但是如果用手的话，应该会勃起吧", TranslationQuality.repair("笨拙但是如果用手的话，应该会勃起吧>"))
        assertTrue(acceptable("不器用だけど手でなら…", "笨拙但是如果用手的话，应该会勃起吧>"))
        // 两侧都挂、中间夹空格
        assertEquals("这样啊", TranslationQuality.repair(" | 这样啊 ~  "))
    }

    @Test
    fun `截图样本 凭空数字噪声判坏 交给下一级通道重译`() {
        // 原文没有数字，译文「，5 」里的 5 是 OCR 把顿号/浊点误识的结果
        assertFalse(acceptable("私の、中に入れて", "把我的，5 进去吧"))
        // 同一句由下一通道给出的干净译文应正常放行
        assertTrue(acceptable("私の、中に入れて", "把我的放进去了吧"))
    }

    @Test
    fun `数字判据不误杀合法数字`() {
        assertTrue("原文自带数字时不判", acceptable("第5話", "第5话"))
        assertTrue("汉字夹数字不判", acceptable("五歳です", "我今年5岁"))
        assertTrue("外来语 + 数字不判", acceptable("NTR", "NTR 剧情"))
        assertTrue("多位数不判", acceptable("三人です", "有，30个人"))
    }

    @Test
    fun `prompt 结构回声判坏`() {
        assertFalse(acceptable("おはよう", "要求：只输出译文"))
        assertFalse(acceptable("おはよう", "早上好【待译】"))
        assertFalse(acceptable("おはよう", "译文：早上好"))
        assertFalse(acceptable("おはよう", "这句话的意思是早上好"))
        assertFalse(acceptable("おはよう", "【术语表】以下译法已锁定"))
    }

    @Test
    fun `行内装饰符与占位符残骸判坏`() {
        assertFalse("首尾能修掉，行内的修不掉", acceptable("おはよう", "早上>好"))
        assertFalse("私用区占位符没还原", acceptable("おはよう", "早上好\uE000"))
        assertFalse("老口径仍生效", acceptable("__T0__が来る", "他来了 __T0__"))
    }

    @Test
    fun `加戏长句与纯标点判坏`() {
        val rant = "你是日文漫画翻译器，把日文译成简体中文，口语化、简短。要求：1. 只输出译文，不加解释。"
        assertFalse(acceptable("おはよう", rant))
        assertFalse(acceptable("おはよう", "……"))
        assertFalse(acceptable("おはよう", "!!!"))
    }

    @Test
    fun `正常译文一律放行 不被新判据误杀`() {
        assertTrue(acceptable("おはよう", "早上好"))
        assertTrue(acceptable("カラオケに行こう", "去唱卡拉OK吧"))
        assertTrue(acceptable("Tシャツ", "T恤"))
        assertTrue(acceptable("Hな話", "H的话题"))
        assertTrue("长度夸张但合理的口语展开仍放行", acceptable("うん", "嗯……我、我知道了啦，别催我嘛"))
    }

    @Test
    fun `repair 折叠多余空格但不吞掉词间空格`() {
        assertEquals("NTR 剧情", TranslationQuality.repair("  NTR   剧情  "))
    }

    @Test
    fun `读缓存侧 usable 让旧坏译文自动失效`() {
        // 升级前已经落盘的首尾装饰符：不必重译，就地修好
        assertEquals(
            "笨拙但是如果用手的话，应该会勃起吧",
            TranslationQuality.usable("不器用だけど手でなら…", "笨拙但是如果用手的话，应该会勃起吧>")
        )
        // 文档 §3 记录的真机错译：原文「コイツも俺のを弄る様」根本没有数字
        assertEquals(
            null,
            TranslationQuality.usable("コイツも俺のを弄る様", "把我的，5 进去吧")
        )
        assertEquals("早上好", TranslationQuality.usable("おはよう", "早上好"))
    }

    @Test
    fun `usable 幂等 重复校验不会改变结果`() {
        val ja = "おはよう"
        val once = TranslationQuality.usable(ja, " | 早上好 ~ ")
        assertEquals("早上好", once)
        assertEquals(once, TranslationQuality.usable(ja, once!!))
    }

    @Test
    fun `假名残留 任意一个也判坏`() {
        // 2026-12-21 评测：qwen3-1.7b-q4 有 20.7% 的行是半中半日；
        // 旧口径「假名过半」漏掉这些行，收紧为含任意假名即判坏。
        assertFalse("半中半日", acceptable("魔法のリボンを持って", "拿着魔法のリボン"))
        assertFalse("汉字夹假名", acceptable("第１エンジンを失いました", "第１引擎失いました"))
        assertTrue("正常中文不误杀", acceptable("魔法のリボンを持って", "拿着魔法缎带"))
        // 2026-12-21 v2 回归：Sakura 把西文名译成「艾达伍德・斯塔克公爵的长女」，
        // 间隔号 ・(U+30FB) 曾被假名范围误伤，7/600 行被错误降级。
        assertTrue("间隔号不误杀", acceptable("エダード・スターク公の長女です", "艾达伍德・斯塔克公爵的长女"))
        assertTrue("拉丁缩写仍放行", acceptable("NTR", "NTR 剧情"))
    }

    @Test
    fun `整句英文漂移判坏 合法混排不误杀`() {
        // qwen2.5-1.5b-q4 的漂移形态：整句输出英文台词
        assertFalse(acceptable("橋の終わりにあるんだ", "FINISH is on the bridge's end, come on"))
        assertFalse(acceptable("お前は悪者じゃない", "There's a problem, but I'm not a bad guy."))
        assertTrue("卡拉OK", acceptable("カラオケに行こう", "去唱卡拉OK吧"))
        assertTrue("单字母", acceptable("Tシャツ", "T恤"))
        assertTrue("短英文", acceptable("元気ですか", "OK"))
    }

    @Test
    fun `no_think 与 think 开关 行尾无损剥掉 句中判坏`() {
        assertEquals("早上好", TranslationQuality.repair("早上好 /no_think"))
        assertEquals("早上好", TranslationQuality.repair("早上好/think  "))
        assertEquals("早上好", TranslationQuality.usable("おはよう", "早上好 /no_think"))
        assertFalse("句中残留修不掉", acceptable("おはよう", "早上好 /no_think 啊"))
    }

    @Test
    fun `空输出与原句照抄判坏`() {
        assertFalse(acceptable("おはよう", ""))
        assertFalse(acceptable("おはよう", "   "))
        assertFalse(acceptable("おはよう", "おはよう"))
    }

    @Test
    fun `mostlyBroken 仍按过半判 单行噪声不拖整页降级`() {
        assertFalse(
            TranslationQuality.mostlyBroken(
                listOf(
                    "私の、中に入れて" to "把我的，5 进去吧",
                    "おはよう" to "早上好",
                    "ありがとう" to "谢谢",
                )
            )
        )
        assertTrue(
            TranslationQuality.mostlyBroken(
                listOf(
                    "私の、中に入れて" to "把我的，5 进去吧",
                    "ありがとう" to "谢谢，3 啦",
                    "おはよう" to "早上好",
                )
            )
        )
    }
}
