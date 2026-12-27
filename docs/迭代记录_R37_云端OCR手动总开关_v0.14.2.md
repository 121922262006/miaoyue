# R37 云端 OCR 手动总开关（v0.14.2）

- 日期：2026-12-27
- 版本：v0.14.2 / v0.14.2-personal.53
- 来源：`full-feature-review-v0.14.0.md` P1-3：云端 OCR 配好地址就自动上传整页，缺手动总开关（旧个人线 `cloudOcrManualOn` 丢失）。
- 改动：
  - `Prefs.kt` 新增 `cloud_ocr_manual_on` 键（默认 **false**）与 `cloudOcrManualOn/setCloudOcrManualOn`；`cloudOcrEndpoints()` 在总开关关闭时直接返回空表 → `MangaOcr` 探测与上传都走不到云端，只用本机 ML Kit。
  - `Pages.kt` 设置页「云端识别服务（OCR）」上方新增开关行「允许使用云端 OCR 服务」，默认关；打开后提示确认地址可达，关闭后提示只用本机识别。
  - `MangaOcrCloudOcrGateTest` +1：总开关关闭时即使配置地址端点为空；手动打开后才返回端点；测试后恢复默认关并清地址。
- 低风险取舍：默认关与旧个人线一致，老用户升级后需要手动打开一次（避免配过地址就被静默上传）；`CloudOcrWidget` 桌面小组件暂不恢复（列入后续可选项）。
- 单测：公开 2683 项、个人 2730 项（+1）。按用户要求未发手机。