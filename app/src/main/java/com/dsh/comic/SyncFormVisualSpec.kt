package com.dsh.comic

/**
 * WebDAV「跨设备进度同步」弹窗表单与安全提示纯视觉规格（R131 / v0.14.94）。
 *
 * 零 Android View 依赖（图标仅引用 [R.drawable] 资源 id，inputType 为编译期常量值），
 * 供纯 JVM 单测 [SyncFormVisualSpecTest] 直接验证：
 * - 4 个字段行的标签、占位示例、是否密码字段与分组卡尺寸 token；
 * - 密码掩码/明文状态对应的 inputType flag、图标 res id 与按钮 contentDescription；
 * - 根据密码解不开 / 加密存储可用性生成置顶警示与底部常规安全说明；
 * - 汇总地址形态与公网明文校验错误，供按钮原位拦截弹窗关闭时统一取值。
 */
object SyncFormVisualSpec {

    const val FIELD_URL: String = "url"
    const val FIELD_USER: String = "user"
    const val FIELD_PASS: String = "pass"
    const val FIELD_DIR: String = "dir"

    const val DEFAULT_DIR: String = "miaoyue"
    const val FIELD_CARD_RADIUS_DP: Int = 14
    const val CARD_PAD_H_DP: Int = 14
    const val FIELD_TOP_PAD_DP: Int = 9
    const val FIELD_BOTTOM_PAD_DP: Int = 6
    const val EYE_BUTTON_DP: Int = 40
    const val LABEL_SP: Float = 12f
    const val INPUT_SP: Float = 14.5f
    const val NOTE_SP: Float = 12f

    // InputType.TYPE_CLASS_TEXT(0x01) | TYPE_TEXT_VARIATION_PASSWORD(0x80 / 0x90)
    private const val INPUT_TYPE_MASKED_PASSWORD: Int = 0x00000081
    private const val INPUT_TYPE_VISIBLE_PASSWORD: Int = 0x00000091

    data class FieldSpec(
        val key: String,
        val label: String,
        val hint: String,
        val isPassword: Boolean = false,
    )

    data class PasswordVisual(
        val inputType: Int,
        val iconRes: Int,
        val contentDescription: String,
        val visible: Boolean,
    )

    data class SecurityNote(
        val title: String,
        val detail: String,
        val isWarning: Boolean = false,
    )

    /** 表单 4 行固定顺序：地址 / 账号 / 密码 / 子目录，hint 保留具体示例便于照填。 */
    fun fields(): List<FieldSpec> = listOf(
        FieldSpec(FIELD_URL, "WebDAV 地址", "如 https://dav.jianguoyun.com/dav/"),
        FieldSpec(FIELD_USER, "账号", "网盘登录账号或邮箱"),
        FieldSpec(FIELD_PASS, "密码 / 应用密码", "密码或第三方应用专用密码", isPassword = true),
        FieldSpec(FIELD_DIR, "子目录", "默认 miaoyue，如 miaoyue/progress"),
    )

    /**
     * 密码显隐状态映射：默认 [visible]=false 为掩码；图标与文案口径同 RemoteAddActivity。
     * 调用方在切换 inputType 后须重置 `Typeface.DEFAULT` 并把光标移到文本末尾。
     */
    fun passwordVisual(visible: Boolean): PasswordVisual =
        if (visible) {
            PasswordVisual(
                inputType = INPUT_TYPE_VISIBLE_PASSWORD,
                iconRes = R.drawable.ic_eye_off,
                contentDescription = "隐藏密码",
                visible = true,
            )
        } else {
            PasswordVisual(
                inputType = INPUT_TYPE_MASKED_PASSWORD,
                iconRes = R.drawable.ic_eye,
                contentDescription = "显示密码",
                visible = false,
            )
        }

    /** 置顶警示卡条目：仅在密码解不开或系统不支持加密存储时出现，最多 2 条。 */
    fun securityWarnings(unreadable: Boolean, secretSupported: Boolean): List<SecurityNote> {
        val out = ArrayList<SecurityNote>(2)
        if (unreadable) {
            out.add(
                SecurityNote(
                    title = "密码无法在当前设备解开",
                    detail = "换机或恢复过备份后原密码可能失效，请重新填写密码后再保存同步。",
                    isWarning = true,
                )
            )
        }
        if (!secretSupported) {
            out.add(
                SecurityNote(
                    title = "系统过旧，密码将明文保存",
                    detail = "当前系统低于 Android 6，无法启用本机加密存储，请留意设备使用环境。",
                    isWarning = true,
                )
            )
        }
        return out
    }

    /**
     * 地址校验错误归并：优先返回首个非空形态错误，其次空地址兜底，最后返回非空公网明文提示。
     * 上游传入的空白错误串视为无错误并去除首尾空白；全部通过返回 null。
     */
    fun urlError(rawUrl: String, validateError: String?, cleartextError: String?): String? {
        val formatError = validateError?.takeIf { it.isNotBlank() }?.trim()
        if (formatError != null) return formatError
        if (rawUrl.isBlank()) return "WebDAV 地址不能为空"
        return cleartextError?.takeIf { it.isNotBlank() }?.trim()
    }

    /** 底部常规安全说明固定 4 条：http 风险、公网/局域网口径、目录预建、密码本机存储与备份边界。 */
    fun securityNotes(secretSupported: Boolean): List<SecurityNote> = listOf(
        SecurityNote(
            title = "http 明文风险",
            detail = "http:// 为明文传输，同网络他人可能看到账号密码；能开 https 就用 https。",
        ),
        SecurityNote(
            title = "公网仅限 https",
            detail = "公网地址只允许 https；局域网/本机（192.168.x.x、10.x.x.x 等）仍可用 http。",
        ),
        SecurityNote(
            title = "目录需预先建好",
            detail = "子目录需事先在网盘里建好；留空时默认使用 $DEFAULT_DIR。",
        ),
        SecurityNote(
            title = if (secretSupported) "密码本机加密存储" else "密码明文仅存本机",
            detail = if (secretSupported) {
                "密码在本机加密存储，且不会随备份导出或离开本机。"
            } else {
                "当前系统不支持加密，密码以明文仅存本机，且不会随备份导出。"
            },
        ),
    )
}
