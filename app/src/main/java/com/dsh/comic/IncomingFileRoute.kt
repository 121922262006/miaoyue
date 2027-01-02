package com.dsh.comic

import com.dsh.comic.novel.NovelImporter
import com.dsh.comic.novel.NovelParsers
import com.dsh.comic.novel.NovelSniff

/**
 * R109 / v0.14.72：外部「打开 / 分享」文件的统一去向判定（纯逻辑，无 Android 依赖，可 JVM 单测）。
 *
 * 参考 roxycon-dev/Ciallo-Reader（MIT）「本地格式识别 + 外部文件打开」的思路独立实现：
 * 此前 `OpenFileActivity` 只接漫画归档 / PDF，`.txt` / `.epub` 等小说文件分享到喵阅会被直接拒绝；
 * 这里把「小说书架可导入的格式」纳入同一入口，按「小说扩展名优先于 ZIP 魔数」分流：
 * - `.epub` / `.docx` / `.fb2.zip` 本身也是 ZIP，必须先按小说扩展名认领，不能先被 ZIP 魔数抢走；
 * - `.txt` 等纯文本格式无魔数，只按扩展名认领；
 * - `.doc` 旧 Word 仍交给小说导入器给出「请另存为 .docx」的明确提示；
 * - 其余文件走原有 [ArchiveSniff] 魔数 + [LibraryScanner.kindOf] 扩展名口径识别漫画归档 / PDF。
 */
object IncomingFileRoute {

    enum class Target { COMIC, NOVEL, UNSUPPORTED }

    /**
     * @param target 收进哪个书架（或拒绝）
     * @param kind [Target.COMIC] 时的解析器类型（魔数优先，已纠偏）
     * @param legacyDoc 旧版 `.doc`（交给小说导入器报友好错误，不当作可解析格式）
     */
    data class Decision(
        val target: Target,
        val kind: Comic.Kind? = null,
        val legacyDoc: Boolean = false,
    ) {
        val accepted: Boolean get() = target != Target.UNSUPPORTED
    }

    private const val LEGACY_DOC_EXT = "doc"

    /**
     * @param name 显示文件名（provider DISPLAY_NAME 或 URI 末段）
     * @param head 文件头前若干字节（读不到可传 null，仅影响无扩展名 / 误导扩展名的漫画归档识别）
     */
    fun decide(name: String, head: ByteArray?): Decision {
        val ext = NovelParsers.extOf(name)
        if (ext == LEGACY_DOC_EXT) return Decision(Target.NOVEL, legacyDoc = true)
        if (ext in NovelImporter.SUPPORTED_EXTS) return Decision(Target.NOVEL)
        // R114：无扩展名 / 通用 .bin 文件名先按文件头嗅探小说格式（FB2 / MOBI / 旧 DOC），再走漫画归档魔数
        when (NovelSniff.sniff(head)) {
            NovelSniff.Hint.LEGACY_DOC -> return Decision(Target.NOVEL, legacyDoc = true)
            NovelSniff.Hint.FB2, NovelSniff.Hint.MOBI -> return Decision(Target.NOVEL)
            null -> Unit
        }
        val kind = ArchiveSniff.resolve(head, LibraryScanner.kindOf(name))
        return if (kind != null) Decision(Target.COMIC, kind) else Decision(Target.UNSUPPORTED)
    }

    /** 是否支持收进任一书架（供页面空态文案与过滤共用）。 */
    fun accepts(name: String, head: ByteArray?): Boolean = decide(name, head).accepted
}
