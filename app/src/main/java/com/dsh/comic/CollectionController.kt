package com.dsh.comic

import android.app.Activity
import android.app.AlertDialog
import android.widget.EditText

/**
 * 书架「合集编辑」子系统（从 LibraryActivity 拆出）。
 *
 * 这里只收**对话框流程**：归入/新建/移出（[assign]）与重命名/解散（[manage]）。
 * 两条流程的边界条件都不算少 —— 空名静默失败会被当成「点了没反应」、
 * 新建合集要自动聚焦弹键盘、解散前要报本数 —— 值得一个独立的家。
 *
 * **刻意不搬** `rebuildCollectionRow`（合集筛选条的视图组装）与 `shelfCollection`
 * （筛选状态）：它们是书架自身的 UI 状态机，与 `applyFilter` 强耦合，
 * 硬搬等于把 UI 拖进控制器，违背本切片「纯行为搬移」的约定。
 * 数据层本来就在 [ShelfMeta]（静态、可测），这里的职责只是把用户意图写进去。
 *
 * 与 [ImportController] / [ScrapeController] 同构：流程在这，
 * 书架侧能力走 [Host] 回调，避免反向依赖整个 Activity。
 * 纯行为搬移：不改判据、文案与持久化格式，`git revert` 可整步撤销。
 */
class CollectionController(
    private val ctx: Activity,
    private val host: Host,
) {
    interface Host {
        /** 合集数据变了（归入/移出/重命名/解散）：重建筛选条并刷新书架。 */
        fun collectionsChanged()

        /** 对话框输入框一出现就聚焦并弹键盘。 */
        fun focusInput(input: EditText)
    }

    /**
     * 手动新建**空合集**：用户"先把分类建好，再慢慢往里放书"。
     * 原来合集只能从"把书归入"这个动作里派生 —— 没有书就没有合集，先规划分类不可能。
     */
    fun createEmpty() {
        val input = EditText(ctx).apply { hint = "合集名" }
        val dlg = AlertDialog.Builder(ctx)
            .setTitle("新建合集")
            .setMessage("可先建空的，之后长按书 → 归入合集。")
            .setView(input)
            .setPositiveButton("创建") { _, _ ->
                val name = input.text.toString().trim()
                ShelfMeta.collectionNameError(ShelfMeta.collections(ctx), name)?.let {
                    Feedback.warn(ctx, it, 20)
                    return@setPositiveButton
                }
                if (ShelfMeta.declareCollection(ctx, name)) {
                    Feedback.ok(ctx, "已创建空合集「$name」", 20)
                    host.collectionsChanged()
                } else {
                    Feedback.err(ctx, "创建失败", 20)
                }
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener { host.focusInput(input) }
        dlg.show()
    }

    /** 把选中的书归入合集（1 本或多本都走这里） */
    fun assign(keys: Collection<String>) {
        if (keys.isEmpty()) return
        // 候选合集同样按可见性过滤：不然"把书放进合集"的弹窗会列出私密合集名
        val cols = PrivateShelf.visibleCollections(ctx).toMutableList()
        val input = EditText(ctx).apply {
            hint = "合集名"
            setText(if (keys.size == 1) ShelfMeta.get(ctx, keys.first()).collection else "")
        }
        // R126：候选合集改圆角卡选项行，单本/多本共同合集用 accent_soft + ✓ 标出当前值。
        val currentCol = MenuVisualSpec.commonCollection(
            keys.map { ShelfMeta.get(ctx, it).collection }, ShelfMeta.NO_COLLECTION,
        )
        val selectedIdx = MenuVisualSpec.selectedIndex(cols, currentCol)
        val options = ArrayList<UiKit.OptionRowData>(cols.size + 1)
        cols.forEachIndexed { idx, name ->
            options += UiKit.OptionRowData(name, iconRes = R.drawable.ic_folder, selected = idx == selectedIdx)
        }
        options += UiKit.OptionRowData(MenuVisualSpec.NEW_COLLECTION_LABEL, iconRes = R.drawable.ic_add_folder)
        lateinit var dlg: AlertDialog
        val optionView = UiKit.optionCardView(ctx, options) { which ->
            dlg.dismiss()
            if (!MenuVisualSpec.isNewCollectionOption(which, cols.size)) {
                ShelfMeta.assign(ctx, keys, cols[which])
                Feedback.ok(ctx, "已归入「${cols[which]}」", 20)
                host.collectionsChanged()
            } else {
                val createDlg = AlertDialog.Builder(ctx)
                    .setTitle("新建合集")
                    .setView(input)
                    .setPositiveButton("创建") { _, _ ->
                        val name = input.text.toString().trim()
                        val err = ShelfMeta.collectionNameError(ShelfMeta.collections(ctx), name)
                        if (err != null) {
                            Feedback.warn(ctx, err, 20)
                            return@setPositiveButton
                        }
                        ShelfMeta.assign(ctx, keys, name)
                        Feedback.ok(ctx, "已归入「$name」", 20)
                        host.collectionsChanged()
                    }
                    .setNegativeButton("取消", null)
                    .create()
                // 输入框自动聚焦 + 弹键盘：不然用户得先点一下才能打字（实测很容易被当成"点不动"）
                createDlg.setOnShowListener { host.focusInput(input) }
                createDlg.show()
            }
        }
        dlg = AlertDialog.Builder(ctx)
            .setTitle("把 ${keys.size} 本放进合集")
            .setView(optionView)
            .setNeutralButton("移出合集") { _, _ ->
                ShelfMeta.assign(ctx, keys, ShelfMeta.NO_COLLECTION)
                Feedback.info(ctx, "已移出合集", 20)
                host.collectionsChanged()
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.show()
        UiKit.padBottom(optionView, ctx)
    }

    /** 设置页入口：管理合集（重命名 / 解散） */
    fun manage() {
        val cols = PrivateShelf.visibleCollections(ctx)
        if (cols.isEmpty()) {
            createEmpty()
            return
        }
        // 第一项固定为「新建」：管理页里顺手建，不用回书架找「＋」
        // R126：列表与二级动作弹窗都改圆角卡选项行；原「返回 / 关闭 / 取消」按钮与回调不变。
        val options = ArrayList<UiKit.OptionRowData>(cols.size + 1)
        options += UiKit.OptionRowData(MenuVisualSpec.NEW_COLLECTION_LABEL, iconRes = R.drawable.ic_add_folder)
        cols.forEach { name ->
            options += UiKit.OptionRowData(name, iconRes = R.drawable.ic_folder)
        }
        lateinit var dlg: AlertDialog
        val optionView = UiKit.optionCardView(ctx, options) { which ->
            dlg.dismiss()
            if (which == 0) {
                createEmpty()
                return@optionCardView
            }
            val current = cols[which - 1]
            val n = PrivateShelf.visibleCountIn(ctx, current)
            val subOptions = listOf(
                UiKit.OptionRowData("重命名"),
                UiKit.OptionRowData("解散合集"),
            )
            lateinit var subDlg: AlertDialog
            val subView = UiKit.optionCardView(ctx, subOptions) { op ->
                subDlg.dismiss()
                if (op == 0) {
                    val input = EditText(ctx).apply { setText(current) }
                    val editDlg = AlertDialog.Builder(ctx)
                        .setTitle("重命名合集")
                        .setView(input)
                        .setPositiveButton("保存") { _, _ ->
                            val target = input.text.toString().trim()
                            val err = ShelfMeta.collectionNameError(
                                ShelfMeta.collections(ctx), target, self = current,
                            )
                            if (err != null) {
                                Feedback.warn(ctx, err, 20)
                                return@setPositiveButton
                            }
                            if (ShelfMeta.renameCollection(ctx, current, target)) {
                                host.collectionsChanged()
                            }
                        }
                        .setNegativeButton("取消", null)
                        .create()
                    editDlg.setOnShowListener { host.focusInput(input) }
                    editDlg.show()
                } else {
                    ShelfMeta.deleteCollection(ctx, current)
                    Feedback.ok(ctx, "已解散「$current」（书还在）", 22)
                    host.collectionsChanged()
                }
            }
            subDlg = AlertDialog.Builder(ctx)
                .setTitle("$current（$n 本）")
                .setView(subView)
                .setNegativeButton("返回", null)
                .create()
            subDlg.show()
            UiKit.padBottom(subView, ctx)
        }
        dlg = AlertDialog.Builder(ctx)
            .setTitle("管理合集")
            .setView(optionView)
            .setNegativeButton("关闭", null)
            .create()
        dlg.show()
        UiKit.padBottom(optionView, ctx)
    }
}
