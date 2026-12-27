# 迭代记录 R25：Mihon 对话框收尾与临时下载残留清理（v0.13.490）

## 改动
1. `app/src/main/java/com/dsh/comic/MihonActivity.kt`
   - `importApk` / `doSearch` / `openManga` 三处加载框改用 `try { withContext(...) } finally { dlg.dismiss() }`，异常或协程取消时不再遗留加载对话框；
   - `downloadChapter` 的 IO 块加 `try/finally`：无论失败、取消还是成功替换，退出时若 `*.tmp` 仍存在就递归删除，避免残留临时目录占用空间。
2. 单测：`MihonDownloadTest` 新增 `commitRemovesStalePagesNotInNewStage`（新页集合少于旧目录时，旧多余页不残留）。

## 验证
- 定向：`MihonDownloadTest` BUILD SUCCESSFUL
- 全量门禁：公开 2662 项 / 个人 2687 项（基线 2661/2686，+1）
- 数据安全：只删 `*.tmp` 临时目录；已提交的正式下载目录与旧章节保留逻辑不变。

## 审查报告
`mihon-dialog-review-v0.13.490.md`
