# 迭代记录 R32：动画 WebP 头部解析越界防护（v0.13.497）

## 改动
1. `app/src/main/java/com/dsh/comic/WebpAnim.kt`：读取 chunk 长度后先校验 `size >= 0` 且 `payloadStart + size <= b.size`；`VP8X` 额外要求 `size >= 1` 再读标志位（修复截断文件 `b[i+8]` 越界崩溃）；非 VP8X 步进用 Long 计算并拒绝 `step > Int.MAX_VALUE` 或越过包尾（修复 `size = Int.MAX_VALUE` 时 `i` 溢出回绕成负下标）。
2. `WebpAnimTest`：新增 `isAnimated_truncatedVp8xHeader_returnsFalseWithoutCrash`、`isAnimated_intMaxChunkSize_returnsFalseWithoutCrash`（+2）。
3. 低风险保守取舍：对损坏/截断的 WebP 一律按“非动画”返回 false，交由既有静态第一帧回退路径；不改正常样本的判定。

## 验证
- 定向：`WebpAnimTest` BUILD SUCCESSFUL
- 全量门禁：公开 2676 项 / 个人 2701 项（基线 2674/2699，+2）
- 数据安全：仅解析内存字节，不涉及存储。

## 审查报告
`webpanim-review-v0.13.497.md`