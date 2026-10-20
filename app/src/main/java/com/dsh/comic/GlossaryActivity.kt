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

        fun row(vararg texts: Pair<String, () -> Unit>): View =
            LinearLayout(this@GlossaryActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                for ((i, t) in texts.withIndex()) {
                    addView(MaterialButton(this@GlossaryActivity).apply {
                        text = t.first
                        textSize = 14f
                        minWidth = 0
                        minimumWidth = 0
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
            "从本书自动抽取" to { explainAutoExtract() },
        ).apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        })
    }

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
                "填了日文但中文留空 = 停用该条内置术语）。「导出…」产生的文件可直接分享给他人导入。"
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

    private fun collectValidEntries(): List<GlossaryEntry> =
        rows.mapNotNull { (ja, zh) ->
            val j = ja.text.toString().trim()
            val z = zh.text.toString().trim()
            // 只存两侧都填了的：半条术语既没法掩码也没法还原，存了反而是噪声
            if (j.isNotEmpty() && z.isNotEmpty()) runCatching { GlossaryEntry(ja = j, zh = z) }.getOrNull()
            else null
        }

    private fun doSave() {
        val entries = collectValidEntries()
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

    private fun explainAutoExtract() {
        AlertDialog.Builder(this)
            .setTitle("从本书自动抽取")
            .setMessage("自动抽取需要先有已翻译的页面作为语料。请在阅读器里翻译几页之后再回来。")
            .setPositiveButton(android.R.string.ok, null)
            .show()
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
