package com.dsh.comic.llm

import com.dsh.comic.Prefs

/**
 * 云端 LLM 配置的「就地编辑」纯逻辑（v0.13.459）。
 *
 * 之前列表只有「新增 / 删除」，想改一个 URL 或换模型只能删了重填（Key 也得重粘）。
 * 现在点「编辑当前配置」会打开**同一个**表单，字段回填原配置，保存时替换原条目而不是追加。
 *
 * Key 的策略保持不变：**不回显**（打开编辑时输入框永远为空，hint 说明「留空保持原 Key 不变」），
 * 留空保存沿用原 Key；输入了新 Key 才覆盖。这样既不会把已有 Key 明文摆在屏幕上，
 * 也不会因为用户没动 Key 输入框就把 Key 清空。
 */
object CloudProfileEdit {

    /** 编辑表单里的原始输入（未经 trim / 默认名处理）。 */
    data class Form(
        val name: String,
        val url: String,
        val keyInput: String,
        val model: String,
    )

    /** 打开表单时的回填值：编辑态回填名称/地址/模型，Key 一律留空。 */
    fun prefill(existing: Prefs.CloudProfile?): Form = Form(
        name = existing?.name.orEmpty(),
        url = existing?.url.orEmpty(),
        keyInput = "",
        model = existing?.model.orEmpty(),
    )

    /** Key 输入框 hint：编辑态说明留空会保留原 Key，新增态保持原来的提示。 */
    fun keyHint(editing: Boolean): String =
        if (editing) "API Key（留空保持原 Key 不变）" else "API Key（自建端点可留空）"

    /** 保存时实际写入的 Key：输入了新值用新值，留空则沿用原配置的 Key。 */
    fun resolveKey(existing: Prefs.CloudProfile?, keyInput: String): String {
        val k = keyInput.trim()
        return if (k.isNotEmpty()) k else existing?.key.orEmpty()
    }

    /**
     * 把表单写回配置列表。
     *
     * @param profiles 保存前的完整列表
     * @param editIndex 正在编辑的下标；null 或越界视为新增
     * @param form 用户当前输入
     */
    fun apply(
        profiles: List<Prefs.CloudProfile>,
        editIndex: Int?,
        form: Form,
    ): List<Prefs.CloudProfile> {
        val validIndex = editIndex?.takeIf { it in profiles.indices }
        val existing = validIndex?.let { profiles[it] }
        val fallbackName = existing?.name?.trim()?.ifEmpty { null } ?: "配置 ${profiles.size + 1}"
        val profile = Prefs.CloudProfile(
            name = form.name.trim().ifEmpty { fallbackName },
            url = form.url.trim(),
            key = resolveKey(existing, form.keyInput),
            model = form.model.trim(),
        )
        val out = profiles.toMutableList()
        if (validIndex != null) out[validIndex] = profile else out.add(profile)
        return out
    }

    /** 保存后应该选中的下标：编辑保持原位，新增选中最后一条。 */
    fun targetIndex(sizeBefore: Int, editIndex: Int?, newSize: Int): Int =
        if (editIndex != null && editIndex in 0 until sizeBefore) editIndex
        else (newSize - 1).coerceAtLeast(0)
}