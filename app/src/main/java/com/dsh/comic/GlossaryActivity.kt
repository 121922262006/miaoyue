package com.dsh.comic

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.dsh.comic.translate.DefaultGlossary
import com.dsh.comic.translate.GlossaryEntry
import com.dsh.comic.translate.GlossaryStore
import com.dsh.comic.translate.TermExtractor
import com.dsh.comic.translate.TranslateStore
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 术语表管理（书级）：日文原文 → 固定中文译法。
 *
 * 为什么单独开一个 Activity：术语表是「人工校正的资产」，需要一个安静、
 * 可以逐条编辑的地方；塞进阅读器弹窗里没法承载增删改。
 *
 * 不在这里做 OCR / 解码图片 —— 「自动抽取」依赖已翻译页面的语料，
 * 那是阅读器的职责，这里只负责编辑和落盘。
 */
class GlossaryActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_BOOK_KEY = "book_key"
        const val EXTRA_BOOK_TITLE = "book_title"
    }

    private lateinit var bookKey: String
    private lateinit var listContainer: LinearLayout
    private lateinit var hintView: TextView

    /** 每行一对输入框，保存时按顺序收集 */
    private val rows = mutableListOf<Pair<EditText, EditText>>()

    /** 有未保存改动时，返回键要先确认（改动含「增删行」） */
    private var dirty = false

    /** 本次会话是否已成功落盘，落盘后返回不再拦 */
    private var saved = false

    /** 导入：外部 JSON → 覆盖同名行（导入是显式动作，以文件为准） */
    private val pickGlossary = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val imported = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?.let { GlossaryStore.importJson(it) }
                }.getOrNull().orEmpty()
            }
            if (imported.isEmpty()) {
                Feedback.err(this@GlossaryActivity, "导入失败：文件里没有可用条目")
                return@launch
            }
            applyImported(imported)
            Feedback.ok(this@GlossaryActivity, "已导入 ${imported.size} 条，记得点「保存」")
        }
    }

    /** 导出：本书实际生效的术语（内置 + 书级覆盖），可直接分享给别人导入 */
    private val createGlossary = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                val merged = GlossaryStore.effective(this@GlossaryActivity, bookKey)
                GlossaryStore.exportJson(bookKey, merged)
            }
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(text) }
                    true
                }.getOrDefault(false)
            }
            if (ok) Feedback.ok(this@GlossaryActivity, "已导出 ${GlossaryStore.importJson(text).size} 条")
            else Feedback.err(this@GlossaryActivity, "导出失败：写入文件出错")
        }
    }

    /** 导出 A/B 度量记录（JSONL）：停用/启用各翻同一页后，按 hash 对齐对比。 */
    private val exportAbLog = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-ndjson")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    java.io.File(filesDir, PageTranslator.AB_LOG_NAME).takeIf { it.exists() }?.readText()
                }.getOrNull().orEmpty()
            }
            if (text.isBlank()) {
                Feedback.err(this@GlossaryActivity, "还没有度量记录：先在阅读页翻译几页（可开/关 A/B 各翻一次）")
                return@launch
            }
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(text) }
                    true
                }.getOrDefault(false)
            }
            val n = text.count { it == '\n' }
            if (ok) Feedback.ok(this@GlossaryActivity, "已导出 $n 条度量记录")
            else Feedback.err(this@GlossaryActivity, "导出失败：写入文件出错")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        bookKey = intent.getStringExtra(EXTRA_BOOK_KEY)?.trim().orEmpty()
        if (bookKey.isEmpty()) {
            // 没有 key 就没法定位文件，直接退出比留一个空页面好
            Toast.makeText(this, "缺少书籍标识，无法打开术语表", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val bookTitle = intent.getStringExtra(EXTRA_BOOK_TITLE)?.takeIf { it.isNotBlank() } ?: bookKey

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.cPage(this@GlossaryActivity))
        }
        root.addView(buildHeader(bookTitle))
        root.addView(buildHint())
        root.addView(buildListArea(), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        root.addView(buildBottomButtons())
        setContentView(root)

        loadEntries()
    }

    // ---- 界面搭建 ----

    private fun buildHeader(bookTitle: String): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
            setBackgroundColor(UiKit.cRow(this@GlossaryActivity))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            )
        }
        // 项目没有 ic_back 资源，用文字「←」最稳，不引入新 drawable
        bar.addView(TextView(this).apply {
            text = "←"
            textSize = 22f
            setTextColor(UiKit.cTitle(this@GlossaryActivity))
            setPadding(dp(6), 0, dp(18), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { handleBack() }
        })
        bar.addView(TextView(this).apply {
            text = "术语表 · $bookTitle"
            textSize = 17f
            setTextColor(UiKit.cTitle(this@GlossaryActivity))
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        bar.addView(MaterialButton(this).apply {
            text = "保存"
            textSize = 14f
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(18), 0, dp(18), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)
            )
            setOnClickListener { doSave() }
        })
        return bar
    }

    private fun buildHint(): View {
        hintView = TextView(this).apply {
            textSize = 12f
            setTextColor(UiKit.cValue(this@GlossaryActivity))
            setPadding(dp(18), dp(10), dp(18), dp(10))
            text = "这里填过的词，全书都会按这个译法翻译（内置通用术语会自动生效）。"
        }
        return hintView
    }

    private fun buildListArea(): View {
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        return ScrollView(this).apply { addView(listContainer) }
    }

    private fun buildBottomButtons(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(14))
        setBackgroundColor(UiKit.cRow(this@GlossaryActivity))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )

        // btnTextSize 放在 vararg 之后（Kotlin 只能用命名参数传），避免和 MaterialButton 自己的
        // textSize 属性在 apply 块里同名打架 —— 同名会被解析成按钮属性，等于自赋值。
        fun row(vararg texts: Pair<String, () -> Unit>, btnTextSize: Float = 14f): View =
            LinearLayout(this@GlossaryActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                // 必须显式给 layoutParams：调用方会 `as LinearLayout.LayoutParams` 改 topMargin，
                // 为 null 时强转直接 NPE（曾导致术语表页一打开就崩）。
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                for ((i, t) in texts.withIndex()) {
                    addView(MaterialButton(this@GlossaryActivity).apply {
                        text = t.first
                        textSize = btnTextSize
                        minWidth = 0
                        minimumWidth = 0
                        // Material3 的 Button 默认带 24dp 左右 padding，三等分后文字可用宽度
                        // 只剩不到 50dp，7 个汉字会折成两行（真机实测「从本书自/动抽取」）。
                        // 压到 4dp 后单行放得下；inset 那 6dp 交给控件自己，不再手动改。
                        setPadding(dp(4), 0, dp(4), 0)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                            if (i > 0) marginStart = dp(8)
                        }
                        setOnClickListener { t.second() }
                    })
                }
            }

        addView(row(
            "+ 添加一条" to { addRow("", "") },
            "导入…" to { pickGlossary.launch(arrayOf("application/json", "text/plain", "*/*")) },
            "导出…" to { createGlossary.launch("术语表-${bookKey.take(24)}.json") },
        ))
        addView(row(
            "从本书自动抽取" to { autoExtractFromBook() },
            "跟随内置…" to { showRebaseDialog() },
            "清理失效…" to { pruneStaleOverrides() },
            // 三个按钮挤一行时 14sp 会把「从本书自动抽取」压成省略号，降到 12.5sp 刚好放得下
            btnTextSize = 12.5f,
        ).apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        })

        // A/B 度量开关（交接文档 §8#1）：临时停用内置术语表，用于同页对比、量化收益。
        // 全局开关（不随书变），放在术语表页底部，避免再多开一个设置入口。
        val abBtn = MaterialButton(this@GlossaryActivity).apply {
            text = abLabel()
            textSize = 13f
            minWidth = 0
            minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                val now = !Prefs.glossaryAbOff(this@GlossaryActivity)
                Prefs.setGlossaryAbOff(this@GlossaryActivity, now)
                text = abLabel()
                Feedback.ok(
                    this@GlossaryActivity,
                    if (now) "已临时停用内置术语表：回阅读页重翻即可对比；再点一次恢复"
                    else "已恢复内置术语表",
                )
            }
        }
        addView(abBtn)

        val abExport = MaterialButton(this@GlossaryActivity).apply {
            text = "导出 A/B 度量记录"
            textSize = 13f
            minWidth = 0
            minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(38)
            ).apply { topMargin = dp(6) }
            setOnClickListener { exportAbLog.launch("术语表AB度量-${bookKey.take(24)}.jsonl") }
        }
        addView(abExport)
    }

    /** A/B 开关的按钮文案（跟随当前偏好）。 */
    private fun abLabel(): String =
        if (Prefs.glossaryAbOff(this)) "A/B：内置术语表已停用（点此恢复）"
        else "A/B：临时停用内置术语表（点此对比）"

    /** 一条术语 = [日文输入框] → [中文输入框] [×] */
    private fun addRow(ja: String, zh: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(2), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        fun field(hint: String, value: String): EditText = EditText(this).apply {
            this.hint = hint
            setText(value)
            maxLines = 1
            textSize = 14f
            setTextColor(UiKit.cTitle(this@GlossaryActivity))
            setHintTextColor(UiKit.cValue(this@GlossaryActivity))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    dirty = true
                    // 保存后继续编辑时，saved 必须失效，否则返回键会直接退出不弹确认
                    saved = false
                }
            })
        }

        val etJa = field("日文原文", ja)
        val etZh = field("中文译法", zh)
        row.addView(etJa)
        row.addView(TextView(this).apply {
            text = "→"
            textSize = 14f
            setTextColor(UiKit.cValue(this@GlossaryActivity))
            setPadding(dp(4), 0, dp(4), 0)
        })
        row.addView(etZh)
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(UiKit.cIcon(this@GlossaryActivity))
            setPadding(dp(10), dp(10), dp(6), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setOnClickListener {
                listContainer.removeView(row)
                rows.removeAll { it.first === etJa }
                dirty = true
            }
        })
        listContainer.addView(row)
        rows.add(etJa to etZh)
    }

    // ---- 数据 ----

    private fun loadEntries() {
        // GlossaryStore.load 是同步文件 IO，放 IO 线程再回主线程填表
        lifecycleScope.launch {
            val (entries, builtin) = withContext(Dispatchers.IO) {
                val e = runCatching { GlossaryStore.load(this@GlossaryActivity, bookKey) }
                    .getOrDefault(emptyList())
                // ★ 列表里只放**本书自己的**条目：内置表有几百条，
                //   全列出来既卡又没法看；内置是隐式生效的（effective 合并）。
                val n = runCatching { DefaultGlossary.entries(this@GlossaryActivity).size }
                    .getOrDefault(0)
                e to n
            }
            hintView.text = "日文原文 → 固定中文译法。内置通用术语 $builtin 条已自动生效（同名以这里为准；" +
                "填了日文但中文留空 = 停用该条内置术语）。内置表升级后旧覆盖会压住新译法，" +
                "点「跟随内置…」可逐条恢复。「导出…」产生的文件可直接分享给他人导入。"
            rows.clear()
            listContainer.removeAllViews()
            if (entries.isEmpty()) addRow("", "") else entries.forEach { addRow(it.ja, it.zh) }
            dirty = false
        }
    }

    /** 导入结果合并进当前编辑区：同名行以导入文件为准，其余行保持不动。 */
    private fun applyImported(imported: List<GlossaryEntry>) {
        val current = rows.map {
            it.first.text.toString().trim() to it.second.text.toString().trim()
        }
        val byJa = imported.associateBy { it.ja }
        val seen = mutableSetOf<String>()
        rows.clear()
        listContainer.removeAllViews()
        for ((ja, zh) in current) {
            if (ja.isNotEmpty()) seen += ja
            addRow(ja, byJa[ja]?.zh ?: zh)
        }
        for (e in imported) {
            if (e.ja in seen) continue
            addRow(e.ja, e.zh)
            seen += e.ja
        }
        dirty = true
        saved = false
    }


    private fun doSave() {
        val pairs = rows.map { it.first.text.toString() to it.second.text.toString() }
        val builtin = DefaultGlossary.load(this).byJa
        val entries = GlossaryStore.collectEditable(pairs, builtin.keys)

        // 保存前预检：这两类问题平时"静默发生"，用户只会觉得术语没生效
        // 1) 重复日文 —— save 会按 ja 去重，后面的译法被悄悄丢掉；
        // 2) 只填日文、中文留空且不在内置表 —— collectEditable 会丢弃（书级空条目无意义）。
        val dup = pairs.map { it.first.trim() }
            .filter { it.isNotEmpty() }
            .groupingBy { it }.eachCount()
            .filterValues { it > 1 }.keys
        val dropped = pairs.count { (ja, zh) ->
            val j = ja.trim()
            j.isNotEmpty() && zh.trim().isEmpty() && j !in builtin
        }
        if (dup.isNotEmpty() || dropped > 0) {
            val sb = StringBuilder()
            if (dup.isNotEmpty()) {
                sb.append("有 ${dup.size} 个日文原文重复（保存时只保留第一条）：\n")
                sb.append(dup.take(8).joinToString("、"))
                if (dup.size > 8) sb.append("…")
                sb.append("\n\n")
            }
            if (dropped > 0) {
                sb.append("有 $dropped 行只填了日文、中文留空，保存时会被忽略。\n")
                sb.append("（只有**内置表里已有**的词条，留空才表示「停用」。）")
            }
            AlertDialog.Builder(this)
                .setTitle("保存前检查")
                .setMessage(sb.toString())
                .setPositiveButton("继续保存") { _, _ -> persist(entries) }
                .setNegativeButton("返回修改", null)
                .show()
            return
        }
        persist(entries)
    }

    private fun persist(entries: List<GlossaryEntry>) {
        lifecycleScope.launch {
            // save() 返回是否真写成功 —— 它内部 runCatching 过，异常不会抛到这里
            // ★ saveOverrides：与内置表相同的条目不落盘（内置表以后更新仍能生效），
            //   只存差异 + "停用内置"的空译文标记。
            val ok = withContext(Dispatchers.IO) {
                runCatching { GlossaryStore.saveOverrides(this@GlossaryActivity, bookKey, entries) }
                    .getOrDefault(false)
            }
            if (ok) {
                saved = true
                dirty = false
                Feedback.ok(this@GlossaryActivity, "术语表已保存（${entries.size} 条）")
                finish()
            } else {
                // 写盘失败必须让用户知道，不能提示「已保存」然后什么都没写进去
                Feedback.err(this@GlossaryActivity, "保存失败：术语表文件写入出错")
            }
        }
    }

    /**
     * 「从本书自动抽取」：用已翻译页面的日文原文当语料，抽出反复出现的专名/术语，
     * 追加成空译法的草稿行，用户填中文再保存。
     *
     * 为什么必须先翻译几页：语料只存在于 `TranslateStore` 的 manifest（原文随译文一起存）。
     * 以前这里只弹一句"请先翻译几页"就结束 —— 用户点完什么也拿不到，等于假按钮。
     *
     * 只抽**还没有的**候选，且不写盘：草稿行交给用户确认（空白中文会被
     * `collectEditable` 丢掉，不会污染术语表文件）。
     */
    private fun autoExtractFromBook() {
        lifecycleScope.launch {
            val (pages, existing) = withContext(Dispatchers.IO) {
                val corpus = runCatching {
                    TranslateStore.load(this@GlossaryActivity, bookKey).values
                        .sortedBy { it.index }
                        .flatMap { p -> p.bubbles.map { it.text } }
                }.getOrDefault(emptyList())
                val known = runCatching {
                    GlossaryStore.effective(this@GlossaryActivity, bookKey).map { it.ja }.toSet()
                }.getOrDefault(emptySet())
                corpus to known
            }
            if (pages.isEmpty()) {
                AlertDialog.Builder(this@GlossaryActivity)
                    .setTitle("还没有语料")
                    .setMessage("自动抽取只读**已翻译页面**的原文。请先在阅读器里翻几页（「翻译本页」或长按→「翻译整本」），再回来抽取。")
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                return@launch
            }
            // 已在编辑区的也排除，免得同一行出现两次
            val inEditor = rows.map { it.first.text.toString().trim() }.toSet()
            val fresh = TermExtractor.extract(pages, limit = 60)
                .filterNot { it in existing || it in inEditor }
                .take(40)
            if (fresh.isEmpty()) {
                Feedback.ok(this@GlossaryActivity, "本书语料里没有新的候选词（共 ${pages.size} 句）", 30)
                return@launch
            }
            AlertDialog.Builder(this@GlossaryActivity)
                .setTitle("从本书抽取候选（${fresh.size} 个）")
                .setMessage(
                    "来自 ${pages.size} 句已翻译原文，按出现次数排序。\n" +
                        "添加后请给它们填中文译法；空着的行保存时会被忽略。\n\n" +
                        fresh.joinToString("、")
                )
                .setPositiveButton("添加") { _, _ ->
                    fresh.forEach { addRow(it, "") }
                    dirty = true
                    saved = false
                    Feedback.ok(this@GlossaryActivity, "已添加 ${fresh.size} 行草稿，填好中文后保存", 30)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /**
     * 「跟随内置…」：把书级覆盖里有同名内置条目的项列出来，点一项就恢复内置译法。
     *
     * 场景：内置表升级改了某条译法，但用户早先手改过的同名覆盖仍在压着它 ——
     * 界面上两条都"看起来正常"，用户只会觉得"内置更新没生效"。
     * 这里按条目给退路，比"清空整本术语表"安全得多。
     */
    private fun showRebaseDialog() {
        lifecycleScope.launch {
            val (builtin, overrides) = withContext(Dispatchers.IO) {
                val b = runCatching { DefaultGlossary.load(this@GlossaryActivity).byJa }
                    .getOrDefault(emptyMap())
                val o = runCatching { GlossaryStore.load(this@GlossaryActivity, bookKey) }
                    .getOrDefault(emptyList())
                b to o
            }
            val conflicts = overrides.filter { it.ja in builtin }
            if (conflicts.isEmpty()) {
                Feedback.ok(this@GlossaryActivity, "没有跟随内置的覆盖项", 26)
                return@launch
            }
            val labels = conflicts.map { e ->
                val cur = e.zh.ifEmpty { "（停用）" }
                "${e.ja}：$cur → 内置 ${builtin.getValue(e.ja).zh}"
            }.toTypedArray()
            AlertDialog.Builder(this@GlossaryActivity)
                .setTitle("跟随内置译法（${conflicts.size} 项）")
                .setItems(labels) { _, which ->
                    val ja = conflicts[which].ja
                    lifecycleScope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            runCatching {
                                GlossaryStore.dropOverride(this@GlossaryActivity, bookKey, ja)
                            }.getOrDefault(false)
                        }
                        if (ok) {
                            Feedback.ok(this@GlossaryActivity, "已恢复内置：$ja", 26)
                            loadEntries()
                            // 还有别的覆盖项就再列一次，省得用户反复点按钮
                            showRebaseDialog()
                        } else {
                            Feedback.err(this@GlossaryActivity, "恢复失败：$ja", 26)
                        }
                    }
                }
                .setPositiveButton(android.R.string.cancel, null)
                .show()
        }
    }

    /**
     * 清理**失效覆盖**：书级 "停用内置" 标记指向的词，内置表里已经没有了。
     *
     * 只清「中文为空 + 内置无此词」这一类（见 `GlossaryStore.staleEntries`）。
     * 用户显式改过的译法一条都不碰 —— 那是他的资产，删了没法恢复。
     */
    private fun pruneStaleOverrides() {
        lifecycleScope.launch {
            val stale = withContext(Dispatchers.IO) {
                runCatching {
                    val builtin = DefaultGlossary.load(this@GlossaryActivity).byJa.keys
                    GlossaryStore.staleEntries(GlossaryStore.load(this@GlossaryActivity, bookKey), builtin)
                }.getOrDefault(emptyList())
            }
            if (stale.isEmpty()) {
                Feedback.ok(this@GlossaryActivity, "没有失效覆盖：书级条目都还对得上内置表", 26)
                return@launch
            }
            val preview = stale.take(6).joinToString("、") { it.ja } +
                if (stale.size > 6) " 等 ${stale.size} 条" else ""
            AlertDialog.Builder(this@GlossaryActivity)
                .setTitle("清理失效覆盖（${stale.size} 项）")
                .setMessage(
                    "这些条目是「停用内置术语」的标记，但内置表里已经没有对应的词了" +
                        "（内置删词后残留），留着不会有任何效果。\n\n$preview"
                )
                .setPositiveButton("清理") { _, _ ->
                    lifecycleScope.launch {
                        val n = withContext(Dispatchers.IO) {
                            runCatching { GlossaryStore.pruneStale(this@GlossaryActivity, bookKey) }
                                .getOrDefault(0)
                        }
                        if (n > 0) {
                            Feedback.ok(this@GlossaryActivity, "已清理 $n 条失效覆盖", 26)
                            loadEntries()
                        } else {
                            Feedback.err(this@GlossaryActivity, "清理失败：术语表写入出错", 26)
                        }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    // ---- 返回 ----

    private fun handleBack() {
        if (!dirty || saved) { finish(); return }
        AlertDialog.Builder(this)
            .setTitle("放弃修改？")
            .setMessage("有未保存的修改，确定放弃？")
            .setPositiveButton("放弃") { _, _ -> finish() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBack()
    }

    private fun dp(v: Int): Int = UiKit.dp(this, v)
}
