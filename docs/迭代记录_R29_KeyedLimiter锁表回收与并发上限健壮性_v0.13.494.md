# 迭代记录 R29：KeyedLimiter 锁表回收与并发上限健壮性（v0.13.494）

## 改动
1. `app/src/main/java/com/dsh/comic/KeyedLimiter.kt`：`keys` 由 `String -> Mutex` 改为带引用计数的 `Entry`；`withKey` 在 `compute` 内计数 +1，`finally` 内计数 −1，最后一个使用者退出时移除条目（修复锁表无限增长）；`maxParallel.coerceAtLeast(1)` 避免 `Semaphore(0)` 永久挂起；更新 `trackedKeys` 注释。
2. `KeyedLimiterTest`：原“结束后 trackedKeys==2”改为 0；新增 2 项（+2）：`trackedKeysAreReleasedAfterUse`、`nonPositiveMaxParallelStillRuns`。
3. 低风险保守取舍：并发串行语义（先 key 锁再全局许可）保持不变；只影响诊断字段与空闲资源回收。

## 验证
- 定向：`KeyedLimiterTest` BUILD SUCCESSFUL
- 全量门禁：公开 2671 项 / 个人 2696 项（基线 2669/2694，+2）
- 数据安全：仅内存调度结构，不涉及存储。

## 审查报告
`keyedlimiter-review-v0.13.494.md`