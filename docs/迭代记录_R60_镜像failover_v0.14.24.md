# R60 / v0.14.24 —— 单站多域名镜像 failover（三参考仓清单 P1 · B-03）

- 日期：2026-12-31
- 版本：公开 `v0.14.24` / 个人 `v0.14.24-personal.76`（versionCode 569）
- 目标：规则源可选 `mirrors` 镜像列表（向后兼容）；抓页面 / 取章按候选顺序在传输层失败时自动切镜像；支持手动钉住（钉住后不自动切）；选择与最近可用镜像写进源 JSON 快照，重启保持。

## 改动清单

1. 新 `source/MirrorFailover.kt`（纯 JVM）：
   - `normalizeBase` / `originOf` / `knownBases` / `rewriteTo` / `rebase`（只在已知站点 origin 内重写，外部图床原样保留）；
   - `candidates(primary, mirrors, pinned, lastGood)`：钉住时只返回钉住项；否则最近可用镜像 → 主域 → 其余镜像（去重保序）；
   - `isReachableError`：DNS / 连接 / 超时 / TLS / 网关 5xx（含 408/429）；4xx（除 408/429）不切；
   - 进程内 `lastGood` 记忆（`rememberGood / clearGood / resetForTest`）。
2. `source/ComicSource.kt`：新增 `mirrors: MutableList<String>`、`pinnedMirror`、`lastMirror`；`toJson` / `fromJson` / `fromFlatJson` 往返保存（老 JSON 无字段保持兼容）；镜像基址归一化去重。
3. `source/SourceRuntime.kt`：`sendWithFailover` 按候选基址重写 origin 尝试，成功记住选择（主域成功清掉最近镜像），失败按 `isReachableError` 决定是否换下一个；`rebase(url)` 公开给上层对齐 Referer；`fetchDoc` 与 `images` 首次请求都走 failover；取图结果 URL 也 rebase 到当前基址。
4. `SourceEngine.kt`：取章后的 Referer 使用 `rt.rebase(chapter.url)`；成功后把 `lastMirror` 回写 `SourceStore.recordLastMirror`（快照持久化）。
5. `SourceStore.kt`：`sameRuleContent` 纳入 `mirrors`；`mergeExisting` 保留本地 `pinnedMirror` / `lastMirror`（新导入没带 mirrors 保留旧列表）；新增 `setMirrors(ctx, id, mirrors, pinned)`、`recordLastMirror(ctx, id, base)`。
6. `OnlineActivity.kt`：书源长按菜单新增「镜像与钉住…」→ `showMirrorDialog`（自动 / 钉住主域 / 钉住各镜像，✓ 标当前）/「编辑镜像列表…」；`strings.xml` +11 条。
7. `docs/区域划分.md` 登记 `MirrorFailover.kt`（source 子包前缀规则已覆盖，`check_areas.py` 无需新增根文件映射）。
8. 新 `MirrorFailoverTest.kt`（纯 JVM，11 项）：基址归一化、候选顺序（自动 / 最近镜像优先 / 钉住仅一项）、origin 重写、外部图床不动、传输/网关错误判定、运行时切镜像并 rebase 页面/图片地址、钉住不自动切、记忆与主域恢复清理、JSON 往返与老数据兼容。

## 验证

- 公开 gate 2942 项（2931+11）全绿；个人 gate 3001 项（2990+11）全绿；`check_areas` 0 漏归 0 重归。
- 边界：首轮 `check_areas` 把 `MirrorFailover` 误加进根文件映射（`source/` 子包已由前缀规则归 source），报「映射表文件不存在」，已移除；镜像切换只在传输/网关失败触发，不处理业务风控码；POST 失败重试与 B-02 的幂等约定保持一致（B-02 先在本域重试到上限再抛传输失败，之后才切镜像）。
