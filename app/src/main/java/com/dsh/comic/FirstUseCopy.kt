package com.dsh.comic

import com.dsh.comic.llm.LlmModelManager

/**
 * 首次使用流程的统一文案（v0.13.458）。
 *
 * 为什么单独放一个文件：首启引导（`LibraryActivity.showOnboarding`）、空书架卡片
 * （`renderEmpty`）与阅读器首次翻译提示（`TranslateFirstRunTip`）说的是同一件事
 * ——「本地翻译或云端 LLM 在哪、先下哪个模型」。分散硬编码在三个地方，改档位时
 * 必然漏改一处；这里从 [LlmModelManager.bundledModels] 取模型名与体积，口径与
 * 设置页「本地翻译模型」清单天然一致（不新造术语）。
 *
 * 只做纯字符串拼接：不碰 Android View，单测可直接跑。
 */
object FirstUseCopy {

    /** 首启引导里翻译小节的标题 */
    const val ONBOARD_TRANSLATE_TITLE = "想翻译日文生肉？"

    /** 阅读器一次性提示的标题 */
    const val TRANSLATE_TIP_TITLE = "翻译在这里"

    /** 提示卡关闭按钮 */
    const val TRANSLATE_TIP_CLOSE = "知道了"

    private fun model(id: String): LlmModelManager.Model? =
        LlmModelManager.bundledModels().firstOrNull { it.id == id }

    /** 模型名去掉「 · 档位说明」的后缀，只留「Qwen2.5 1.5B (Q4)」这种主体 */
    private fun shortName(m: LlmModelManager.Model?): String =
        m?.name?.substringBefore(" · ") ?: ""

    private fun approxGb(m: LlmModelManager.Model?): String =
        m?.let { "约 " + LlmModelManager.fmtGigabytes(it.approxBytes) } ?: ""

    /**
     * 模型推荐一句话（与五档口径一致：1.5B 默认推荐 / 4B 强机档 / 7B·8B 旗舰档）。
     * 显式点名「Qwen2.5 1.5B (Q4)」「Qwen3 4B (Q4)」「Sakura 7B」「Qwen3 8B」，体积取自清单。
     */
    fun modelTiers(): String {
        val rec = model(LlmModelManager.DEFAULT_RECOMMENDED_ID)
        val strong = model("qwen3-4b-q4")
        val sakura7b = model("sakura-7b-iq4xs")
        val qwen8b = model("qwen3-8b-q4")
        return "默认推荐 ${shortName(rec)}（${approxGb(rec)}）；" +
            "8GB 内存以上可选 ${shortName(strong)}（${approxGb(strong)}）；" +
            "16GB 内存可试 ${shortName(sakura7b)} / ${shortName(qwen8b)}" +
            "（旗舰档·实验，未真机验证）。"
    }

    /** 首启引导（dialog_onboarding）里的一小节说明：两句话讲清两条路 + 推荐档位 */
    fun translateIntro(): String =
        "本地翻译：设置 →「本地翻译模型」下模型，完全离线；默认推荐 Qwen2.5 1.5B (Q4) 约 1.1 GB，" +
            "8GB+ 可选 Qwen3 4B (Q4)，16GB 可试 Sakura 7B / Qwen3 8B（实验）。\n" +
            "云端 LLM：设置 →「云端 LLM 翻译」填 Key（日文原文会发送到该服务）。"

    /** 空书架状态卡片里追加的一句提示（比首启引导更短） */
    fun emptyShelfHint(): String =
        "点顶栏「翻译」按钮译日文生肉（长按译整章）。「设置 → 本地翻译模型」下模型：" +
            "默认 Qwen2.5 1.5B (Q4) 约 1.1 GB，8GB+ 可选 Qwen3 4B (Q4)，16GB 可试 Sakura 7B / Qwen3 8B；" +
            "也可在「设置 → 云端 LLM 翻译」配云端。"

    /** 阅读器首次进入时的一次性非侵入提示正文 */
    fun translateTipBody(): String =
        "点顶栏的「翻译」按钮译本页，长按可译整章。\n" +
            "本地翻译：在「设置 → 本地翻译模型」下载，" + modelTiers() + "\n" +
            "云端 LLM：在「设置 → 云端 LLM 翻译」选预设填 Key。"
}