# -*- coding: utf-8 -*-
"""把 DeviceScanner / ComicCache 里所有 File.listFiles() 换成 safeList()，
避免非法 UTF-8 文件名触发 JNI SIGABRT。"""
import re

# ---------- DeviceScanner ----------
p = r'app\src\main\java\com\dsh\comic\DeviceScanner.kt'
t = open(p, encoding='utf-8').read()
t = t.replace('''        val children = runCatching { dir.listFiles() }.getOrNull() ?: return''',
              '''        val children = safeList(dir)
        if (children.isEmpty()) return''')
t = t.replace('''        val storage = File("/storage")
        return storage.listFiles()
            ?.filter { it.isDirectory }''',
              '''        val storage = File("/storage")
        return safeList(storage)
            .filter { it.isDirectory }''')
open(p, 'w', encoding='utf-8', newline='').write(t)
print('DeviceScanner ok')

# ---------- ComicCache：导入图片文件夹时也要安全列目录 ----------
p = r'app\src\main\java\com\dsh\comic\ComicCache.kt'
t = open(p, encoding='utf-8').read()
old = '''        val src = DocumentFile.fromTreeUri(ctx, comic.uri) ?: return null
        val target = File(dir(ctx), id).apply { mkdirs() }
        var n = 0
        var total = 0L
        for (f in src.listFiles()) {'''
new = '''        val src = DocumentFile.fromTreeUri(ctx, comic.uri) ?: return null
        val target = File(dir(ctx), id).apply { mkdirs() }
        var n = 0
        var total = 0L
        for (f in runCatching { src.listFiles() }.getOrNull() ?: emptyArray()) {'''
assert old in t, 'copyFolder anchor'
t = t.replace(old, new, 1)

old2 = '''                    val imgs = f.file.listFiles()
                        ?.filter { it.isFile && ZipArchive.isImage(it.name) }
                        ?.sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }
                        ?: emptyList()'''
new2 = '''                    val imgs = DeviceScanner.safeList(f.file)
                        .filter { it.isFile && ZipArchive.isImage(it.name) }
                        .sortedWith { a, b -> NaturalOrder.compare(a.name, b.name) }'''
assert old2 in t, 'importLocal anchor'
t = t.replace(old2, new2, 1)
open(p, 'w', encoding='utf-8', newline='').write(t)
print('ComicCache ok')

# ---------- PpcatImporter：扫皮皮猫目录同样要安全 ----------
p = r'app\src\main\java\com\dsh\comic\PpcatImporter.kt'
t = open(p, encoding='utf-8').read()
t = t.replace('''        val comicDirs = ROOT.listFiles()?.filter { it.isDirectory } ?: return emptyList()''',
              '''        val comicDirs = DeviceScanner.safeList(ROOT).filter { it.isDirectory }''')
t = t.replace('''            cd.listFiles()?.forEach { f ->''',
              '''            DeviceScanner.safeList(cd).forEach { f ->''')
t = t.replace('''                val pages = f.listFiles()
                    ?.filter { it.isFile && it.name.all { ch -> ch.isDigit() } && it.length() > 0 }
                    ?.sortedBy { it.name.toIntOrNull() ?: 0 }
                    ?: emptyList()''',
              '''                val pages = DeviceScanner.safeList(f)
                    .filter { it.isFile && it.name.all { ch -> ch.isDigit() } && it.length() > 0 }
                    .sortedBy { it.name.toIntOrNull() ?: 0 }''')
open(p, 'w', encoding='utf-8', newline='').write(t)
print('PpcatImporter ok')
