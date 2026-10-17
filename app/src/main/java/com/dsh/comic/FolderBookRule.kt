package com.dsh.comic

/**
 * 「一个目录该不该被当成一本书」的判定 —— **两条扫描路径共用**。
 *
 * ## 为什么必须共用
 *
 * 工程里有两条目录扫描路径：
 *   · [DeviceScanner] —— 扫本机真实路径（`File`）
 *   · [LibraryScanner] —— 扫用户用 SAF 选的目录（`DocumentFile`）
 *
 * 它们在 2026-10-09/10-10 各自演化，**同一件事写出了两套判定**：
 * `DeviceScanner` 已经改成「≥ [MIN_IMAGES] 张图 **且** 没有"像书"的子目录」，
 * 而 `LibraryScanner` 还停在旧的「有图就算一本」（`imageCount > 0`）。
 *
 * 后果非常严重（用户可见）：
 *   「导入的根目录里有 1 张海报图 + 几十本漫画子目录」→ SAF 路径只看那张图
 *   就判定"这个目录是一本书"，**并且不再往下递归** → 用户选了一整个漫画库，
 *   扫出来只有一本 1 页的"书"。而同一批文件用「扫描本机」导入却是正常的。
 *
 * 这个 bug 在 `DeviceScanner` 的注释里已经被描述过一次（"扫出来只剩一个迅雷下载"），
 * 说明**根因不是阈值取多少，而是"同一个规则写了两遍"**。所以这里把规则收成一个纯函数，
 * 两条路径都调它 —— 以后改阈值/加条件只需改一处，不会再分叉。
 *
 * 判定规则：
 *  1. 图片数 < [MIN_IMAGES] → **不算书**（避免把塞了几张图的杂项目录当漫画）；
 *  2. 图片数达标，但存在"像书"的子目录 → **不算书**，让位给子目录（否则会吞掉整棵子树）；
 *  3. 图片数达标且没有像书的子目录 → **算一本**（这是真漫画目录，可能还带 `特典/` 之类）。
 *
 * **纯逻辑，可单测。**
 */
object FolderBookRule {

    /** 一个目录要被当成"一本图片书"，至少得有这么多张图。 */
    const val MIN_IMAGES = 8

    /**
     * @param imageCount 本目录**直属**的图片文件数（不递归）
     * @param hasBookLikeSubdir 是否存在"自己就像一本书"的子目录
     *        （即该子目录直属图片数 ≥ [MIN_IMAGES]）
     */
    fun isBookFolder(imageCount: Int, hasBookLikeSubdir: Boolean): Boolean =
        imageCount >= MIN_IMAGES && !hasBookLikeSubdir

    /**
     * 某个子目录是否"像一本书" —— 只看它直属的图片数。
     * 与 [isBookFolder] 分开，是因为扫描器在遍历时只数得动图片、还不知道更深的信息。
     */
    fun looksLikeBook(subImageCount: Int): Boolean = subImageCount >= MIN_IMAGES
}
