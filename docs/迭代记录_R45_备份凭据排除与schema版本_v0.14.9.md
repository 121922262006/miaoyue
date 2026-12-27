# 迭代记录 R45：备份凭据排除 + schemaVersion + 恢复后内存重载（v0.14.9）

- 日期：2026-12-27
- 类型：三参考仓清单 P1（A-09 第一阶段）
- 范围：公开版 + 个人版同源改动

## 改动

- **凭据排除（导出 + 恢复双向）**
  - `Backup.SECRET_PREFS_KEYS`（10 键）：`private_shelf_pin_salt`、`private_shelf_pin_hash`、`sync_webdav_url`、`sync_webdav_user`、`sync_webdav_pass`、`caiyun_token`、`cloud_profiles`、`cloud_profile_index`、`cloud_llm_key`、`proxy_pass`。
  - `shouldSkipSecretPref(key)` 纯函数；`exportJson` 跳过全部凭据键（取代原来仅跳过 PIN 两键）；`importJson` 恢复 `prefs` 时同样跳过，旧备份即便带着凭据也不覆盖本机值。
- **schemaVersion**
  - 新增 `Backup.SCHEMA = 1`；导出顶层写 `"schemaVersion": 1`；恢复读取 `optInt("schemaVersion", 0)` 并以 `schemaCompatible` 判定（0..SCHEMA 可读，旧备份缺省 0 可读；高于 SCHEMA 抛「备份格式过新」）；`Result` 增 `schemaVersion` 字段回带。
- **恢复后内存重载**
  - 新增 `Backup.reloadAfterRestore(ctx)`：逐项 `runCatching` 独立容错——`ShelfMeta.all(revalidate)`、`ShelfGhosts.all(revalidate)`、`NovelStore.clearMemory()`、`ProxyConfig.refresh`、`DownloadQueue.onNetworkChanged()`；`importJson` 结束调用并把成功项数写入 `Result.note`。
- **测试**：新增 `BackupSecretsSchemaTest` 12 项（schema 常量与兼容函数边界、凭据清单无空白无重复、⊆ `ALL_GLOBAL_PREFS_KEYS`、各类凭据键命中、普通偏好不误伤、保留白名单凭据 ⊆ 排除清单）。
- **登记**：`scripts/check_areas.py` → `"BackupSecretsSchemaTest": "library"`；`docs/区域划分.md` 标注 `Backup.kt`（A-09，R45）。

## 门禁

- 公开 gate：2754 项全绿（R44 2742 + 12）；`check_areas.py` 0 漏归 0 重归；`check_debt.py` 0 违规。
- 个人 gate：2813 项全绿（R44 2801 + 12）。

## 保守取舍

- 凭据不随备份迁移：换机后由用户重新填写 WebDAV / 彩云 / 云端 LLM / 代理密码 / 私密书架 PIN；换取备份文件不泄露口令与 PIN 哈希。
- 恢复仍为「只写不删」口径，不改反删语义。
- 备份弹窗「分类勾选」留到 R46，本轮只做安全底线与 schema/重载。