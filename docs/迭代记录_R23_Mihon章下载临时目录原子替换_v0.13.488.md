# 迭代记录 R23：Mihon 章下载临时目录原子替换（v0.13.488）

## 改动
1. `app/src/main/java/com/dsh/comic/MihonActivity.kt`
   - `downloadChapter` 不再先删正式目录：先写入同级 `*.tmp` 临时目录，全部结束且至少一页成功后由 `MihonDownload.commit(tmp, dir)` 整体替换正式目录；
   - 0 页成功或 `commit` 失败时只清临时目录，已下好的旧章保留不变；
   - 页文件名改用 `MihonDownload.pageFileName(i)`（固定 `Locale.US`），避免非英文区域生成非 ASCII 文件名。
2. 新增 `MihonDownload`（纯函数工具）：`pageFileName`、`commit`（拒绝空/缺失临时目录；先删旧再 rename，失败回退逐文件拷贝）。
3. 单测：新增 `MihonDownloadTest`（纯 JVM，4 项）；`scripts/check_areas.py` 登记 `MihonDownloadTest → mihon`。

## 验证
- 定向：`MihonDownloadTest` BUILD SUCCESSFUL
- 全量门禁：公开 2657 项 / 个人 2682 项（基线 2653/2678，+4）
- 数据安全：失败不再删已下载章；临时目录与正式目录同父目录，替换失败时保留旧目录。

## 待用户复核
- 临时目录名固定为 `<id>.tmp`：同一章并发两次下载会共用同一临时目录（极端情况可能互相干扰），未引入锁；如需要可改成唯一后缀。

## 审查报告
`mihon-download-review-v0.13.488.md`
