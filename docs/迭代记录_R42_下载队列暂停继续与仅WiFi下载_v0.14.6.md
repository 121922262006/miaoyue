# 迭代记录 R42：下载队列暂停/继续与批量操作 + 仅 Wi-Fi 下载 + 重试计划持久化（v0.14.6）

- 日期：2026-12-27
- 类型：三参考仓清单 P0（A-01、A-03、A-06）
- 范围：公开版 + 个人版同源改动

## 改动

- **A-01 暂停 / 继续 + 状态细化 + 批量操作**
  - `DownloadQueue.State` 扩为 `QUEUED / RUNNING / PAUSED / WAITING_FOR_WIFI / DONE / FAILED / CANCELED`；`counts()` 动态长度。
  - 新增 `pause(id)`、`resume(id)`、`pauseAll()`、`resumeAll()`、`pausedCount()`；`cancel / cancelAll / cancelBySource` 覆盖暂停与等待 Wi-Fi；`remove(id)` 只允许终态；`pendingCountOfSource` 含暂停/等待。
  - 队列对话框：`⏸` / `⏳` 状态标记；条目点击按状态提供 暂停 / 继续 / 立即检查 / 取消这个 / 重试 / 移除；neutral 按钮「全部暂停 / 全部继续」；「更多」子菜单含「全部取消」与「仅 Wi-Fi 下载」开关；新增 `strings.xml` 11 条文案。
  - 重启恢复：`DownloadQueuePersist.isPending` 含 `PAUSED` / `WAITING_FOR_WIFI`；`restoreState` 保留 `PAUSED`、`WAITING_FOR_WIFI` 回 `QUEUED` 重判网络。
- **A-03 仅 Wi-Fi 下载**
  - 新增 `source/DownloadNet.kt`：活动网络带 Wi-Fi 传输且不同时带蜂窝传输才算 Wi-Fi；异常按非 Wi-Fi（fail-closed）。
  - 新增 `Prefs.downloadWifiOnly / setDownloadWifiOnly`（键 `download_wifi_only`，默认关，已登记 `Backup.ALL_GLOBAL_PREFS_KEYS`）。
  - `DownloadQueue.networkAllows` 纯函数判据；`pump` 在仅 Wi-Fi 开启且当前非 Wi-Fi 时把 QUEUED 转 `WAITING_FOR_WIFI` 不发请求；`registerDefaultNetworkCallback` + `onNetworkChanged()` 在网络恢复 / 开关变更后重新放行。
- **A-06 重试计划持久化 + 任务身份保护**
  - `DownloadQueuePersist.Record` 增 `retries`、`nextRetryAt`（旧记录缺省 0 兜底）；`Backup.downloadQueueJson/Records` 同步携带。
  - 瞬时失败重排写 `nextRetryAt = now + RetryPolicy.backoffMs(n)`；`pump` 跳过未到期任务并用定时协程到期重新调度；自动重试上限仍为 1，超限转 FAILED 留痕。
  - 完成 / 失败写状态前校验任务对象身份与 `RUNNING` 态，取消后的迟到结果丢弃；`SourceEngine.fetchChapter` 每页前 `ensureActive()`。
- **测试**：新增 `DownloadQueueFlowTest` 12 项（状态迁移、批量操作、取消暂停/等待、remove 守卫、describe、网络判据、退避时间戳、持久化往返与旧记录缺省、restoreState、备份往返）。
- **登记**：`scripts/check_areas.py` + `docs/区域划分.md`。

## 门禁

- 公开 gate：2720 项全绿（R41 2708 + 12）；`check_areas.py` 0 漏归 0 重归；`check_debt.py` 0 违规。
- 个人 gate：2779 项全绿（R41 2767 + 12）。

## 保守取舍

- `MAX_AUTO_RETRIES` 维持 1；暂停不删除已确认页（配合 R41 回执复用）；仅 Wi-Fi 默认关闭，入口在队列对话框「更多」。