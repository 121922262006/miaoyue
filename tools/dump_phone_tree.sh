#!/system/bin/sh
# 导出「扫描器会看到什么」的目录结构快照（联调用，不属于 App）。
# 输出格式：每行 `图片数|目录绝对路径`，图片数封顶 9（阈值是 8，再大行为一致）。
for root in /sdcard/ThunderDownload /sdcard/Download /sdcard/Comics /sdcard/本子 /sdcard/皮皮喵; do
  [ -d "$root" ] || continue
  dirs=$(find "$root" -maxdepth 3 -type d 2>/dev/null)
  for d in $dirs; do
    n=$(ls -a "$d" 2>/dev/null | grep -ciE '\.(jpe?g|png|webp|bmp|gif|avif)$')
    [ "$n" -gt 9 ] && n=9
    echo "$n|$d"
  done
  # 顺带列出压缩包/pdf（扫描器按内容验页数，这里只记名字）
  find "$root" -maxdepth 3 -type f \( -iname '*.zip' -o -iname '*.cbz' -o -iname '*.rar' -o -iname '*.cbr' -o -iname '*.pdf' \) 2>/dev/null |
    while read -r f; do echo "F|$f"; done
done
