package com.dsh.comic

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 阅读设置的**独立页面**（两级结构）。
 *
 * 演进：① 底部抽屉（三十来项挤在 62% 屏高）→ ② 独立单页（用户仍嫌平铺一长列乱）
 * → ③ 现在的**两级**：主页只放「作用范围」开关 + 四个分类入口（阅读模式与方向 /
 * 画面与画质 / 操作与手势 / 屏幕与系统），点进分类才看到具体行（每类 4~9 行）。
 * 行构件与取值文案全部复用 [ReaderSettings]；翻译不在此页：那是阅读器工具栏
 * 「翻译本页 / 长按 = 整章翻译」的入口，与阅读行为无关，留在原处。
 *
 * 生效模型：页面里改动**立即落 Prefs**（杀进程重开也生效），同时置 [dirty] 标记；
 * 阅读器 onResume 消费标记后统一重新应用（`applyReaderSettings`）。跨 Activity
 * 每敲一个开关就实时通知宿主重排，代价大也没必要 —— 返回时一次应用即可。
 */
class ReaderPrefsActivity : AppCompatActivity() {

    companion object {
        /** 主页 → 分类子页的 extra；缺省 = 主页。 */
        const val EXTRA_CATEGORY = "category"

        /** 页面里是否改过设置；由阅读器 onResume 消费并复位（跨 Activity 回调的最小实现）。 */
        @Volatile
        private var dirty = false

        /** 阅读器取走"有变更"标记并复位；true = 回来后要重新应用阅读设置。 */
        fun consumeDirty(): Boolean {
            val d = dirty
            dirty = false
            return d
        }
    }

    /** 是否分类子页；-1 = 主页。 */
    private var category = -1

    private lateinit var listScroll: ScrollView
    private lateinit var listBox: LinearLayout
    private lateinit var titleView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ctx = this
        category = intent.getIntExtra(EXTRA_CATEGORY, -1).let {
            if (it in ReaderSettings.CATEGORY_TITLES.indices) it else -1
        }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            // R129：页面底色改暖米白 bg_page，白色 bg_card_round 圆角分组卡与 bg_row_card 行在日夜都有层次
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.bg_page))
        }

        // ---- 标题栏：返回 + 标题（视觉沿用阅读器顶部栏） ----
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(ctx, 8), UiKit.dp(ctx, 6), UiKit.dp(ctx, 18), UiKit.dp(ctx, 6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiKit.dp(ctx, 54))
        }
        head.addView(ImageButton(ctx).apply {
            // 与阅读器 btn_back 同图标同灰度：这个页是"从阅读器里出来的"，不是"关掉"
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(ContextCompat.getColor(ctx, R.color.icon_tint))
            val tv = TypedValue()
            ctx.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
            background = ContextCompat.getDrawable(ctx, tv.resourceId)
            contentDescription = "返回"
            layoutParams = LinearLayout.LayoutParams(UiKit.dp(ctx, 44), UiKit.dp(ctx, 44))
            setOnClickListener { finish() }
        })
        titleView = TextView(ctx).apply {
            setTextColor(UiKit.cTitle(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        head.addView(titleView)
        root.addView(head)

        // ---- 内容：可滚动列表。改一项就地重绘（值标签跟着变），同时置脏标记 ----
        listScroll = ScrollView(ctx)
        listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        listScroll.addView(listBox, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(listScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        setContentView(root)
        render()
    }

    override fun onResume() {
        super.onResume()
        // 从分类子页回到主页：各分类的摘要要反映刚改过的值
        render()
    }

    private fun render() {
        val ctx = this
        listBox.removeAllViews()

        if (category < 0) {
            // ---- 主页：一键预设 + 作用范围 + 分类入口 ----
            titleView.text = "阅读设置"
            listBox.addView(presetsBlock(ctx))
            listBox.addView(ReaderSettings.scopeBlock(ctx) { render() })
            listBox.addView(headerHint(ctx, "分类 · 逐项细调"))
            for (cat in ReaderSettings.CATEGORY_TITLES.indices) {
                listBox.addView(UiKit.rowChevron(
                    ctx,
                    ReaderSettings.categoryIcon(cat),
                    ReaderSettings.CATEGORY_TITLES[cat],
                    ReaderSettings.categorySummary(ctx, cat),
                ) {
                    startActivity(Intent(ctx, ReaderPrefsActivity::class.java)
                        .putExtra(EXTRA_CATEGORY, cat))
                })
            }
            // 主页摘要要在"从子页回来"时反映新值（onResume → render）

            // ---- 恢复默认：兜底出口。逐项调乱后一键回到出厂值（删键，见 Prefs 的实现）。
            // 放最底、要过确认对话框 —— 它会覆盖用户调好的所有阅读项。
            listBox.addView(UiKit.rowAction(
                ctx, R.drawable.ic_close, "恢复默认阅读设置",
                "所有阅读项回到出厂值（不影响书签、进度与深色主题）"
            ) {
                android.app.AlertDialog.Builder(ctx)
                    .setTitle("恢复默认阅读设置？")
                    .setMessage("当前所有阅读设置（含本书单独设置）都会回到出厂默认。书签、阅读进度、深色主题不受影响。")
                    .setPositiveButton("恢复默认") { _, _ ->
                        Prefs.resetReadingSettings(ctx)
                        // R70 / C-13：「图片加载」两项也被清回默认 → 同步回 RetryPolicy 并重建客户端
                        runCatching { SourceEngine.applyImageTuning(ctx) }
                        dirty = true
                        render()
                        Feedback.ok(ctx, "已恢复默认阅读设置", bottomMarginDp = 70)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            })
        } else {
            // ---- 分类子页：该分类的全部设置行 ----
            titleView.text = ReaderSettings.CATEGORY_TITLES[category]
            ReaderSettings.fillCategory(ctx, listBox, category, { dirty = true }) { render() }
        }
    }

    /** 列表里的小节标题（"分类"这种轻提示，与行构件同一套视觉）。 */
    private fun headerHint(ctx: AppCompatActivity, text: String): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(UiKit.cValue(ctx))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(UiKit.dp(ctx, 18), UiKit.dp(ctx, 14), UiKit.dp(ctx, 18), UiKit.dp(ctx, 4))
    }

    /**
     * 「一键预设」块：按读者习惯把核心设置打包成 4 档，点一下配好。
     * 放主页最顶上 —— 新用户不需要逐项翻分类；写入层跟随下方「作用范围」。
     * 当前设置与某档完全一致时给该档挂「当前」角标（`ReaderPresets.matching`），
     * 改了任何一项角标就消失 —— 让"预设"始终反映真实状态而不是摆设。
     */
    private fun presetsBlock(ctx: AppCompatActivity): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(headerHint(ctx, "一键预设 · 按习惯配好核心阅读方式"))
        val current = ReaderPresets.matching(ctx)
        for (id in ReaderPresets.TITLES.indices) {
            col.addView(ReaderPresets.rowView(ctx, id, if (current == id) "当前" else null) {
                ReaderPresets.apply(ctx, id)
                dirty = true
                render()   // 「当前」角标与分类摘要都要跟着变
                Feedback.ok(ctx, "已应用：${ReaderPresets.TITLES[id]}", bottomMarginDp = 70)
            })
        }
        return col
    }
}
