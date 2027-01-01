package com.dsh.comic

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R86 / A-11：缓存目录迁移纯逻辑测试。 */
class CacheMigrationTest {

    private val root: File = Files.createTempDirectory("cachemig").toFile()

    @After fun cleanup() {
        root.deleteRecursively()
    }

    private fun prepSource(): File {
        val s = File(root, "src/comics")
        s.mkdirs()
        File(s, "index.json").writeText("[{\"id\":\"a\"}]")
        File(s, "a").mkdirs()
        File(s, "a/001.jpg").writeBytes(ByteArray(1024) { (it % 251).toByte() })
        File(s, "a/002.jpg").writeBytes(ByteArray(333) { 7 })
        return s
    }

    @Test fun validateRejectsSameInsideAndMissing() {
        val s = prepSource()
        assertNotNull(CacheMigration.validate(s, s))
        assertNotNull(CacheMigration.validate(s, s))
        assertNotNull(CacheMigration.validate(s, File(s, "sub")))
        assertNotNull(CacheMigration.validate(File(s, "a"), s))
        assertNotNull(CacheMigration.validate(File(root, "nope"), File(root, "dst")))
        assertNull(CacheMigration.validate(s, File(root, "dst2")))
    }

    @Test fun migrateCopiesVerifiesAndKeepsSourceWhenNotCleaning() {
        val s = prepSource()
        val t = File(root, "dst/comics")
        var phases = mutableListOf<CacheMigration.Phase>()
        val r = CacheMigration.migrate(s, t, cleanSource = false) { phases += it }
        assertTrue(r.error, r.ok)
        assertEquals(CacheMigration.Phase.DONE, r.phase)
        assertEquals(3, r.copiedFiles)
        assertTrue(s.isDirectory)
        assertNull(CacheMigration.verifyMismatch(s, t))
        assertEquals(CacheMigration.Phase.DONE, CacheMigration.readState(t)?.phase)
        assertEquals(
            listOf(
                CacheMigration.Phase.VALIDATE, CacheMigration.Phase.COPY,
                CacheMigration.Phase.VERIFY, CacheMigration.Phase.COMMIT, CacheMigration.Phase.DONE,
            ),
            phases,
        )
    }

    @Test fun migrateWithCleanSourceDeletesOnlyAfterVerify() {
        val s = prepSource()
        val t = File(root, "dst3/comics")
        val r = CacheMigration.migrate(s, t, cleanSource = true)
        assertTrue(r.error, r.ok)
        assertFalse(s.exists())
        assertTrue(File(t, "index.json").isFile)
        assertTrue(File(t, "a/002.jpg").isFile)
    }

    @Test fun secondRunIsIncrementalAndIdempotent() {
        val s = prepSource()
        val t = File(root, "dst4/comics")
        assertTrue(CacheMigration.migrate(s, t).ok)
        val again = CacheMigration.migrate(s, t)
        assertTrue(again.error, again.ok)
        assertEquals(0, again.copiedFiles)
    }

    @Test fun verifyMismatchDetectsMissingOrDifferentContent() {
        val s = prepSource()
        val t = File(root, "dst5/comics")
        assertTrue(CacheMigration.migrate(s, t).ok)
        File(t, "a/002.jpg").writeBytes(ByteArray(333) { 9 })
        assertEquals("a/002.jpg", CacheMigration.verifyMismatch(s, t)?.replace('\\', '/'))
        File(t, "a/002.jpg").delete()
        assertEquals("a/002.jpg", CacheMigration.verifyMismatch(s, t)?.replace('\\', '/'))
    }

    @Test fun invalidSourceFailsAndLeavesTargetUntouched() {
        val t = File(root, "dst6/comics")
        val r = CacheMigration.migrate(File(root, "missing"), t)
        assertFalse(r.ok)
        assertEquals(CacheMigration.Phase.VALIDATE, r.phase)
        assertFalse(File(t, "index.json").exists())
    }

    @Test fun stateRoundTrip() {
        val t = File(root, "dst7/comics").apply { mkdirs() }
        assertNull(CacheMigration.readState(t))
        val s = File(root, "src7")
        CacheMigration.migrate(prepSource(), t)
        val st = CacheMigration.readState(t)
        assertNotNull(st)
        assertEquals(CacheMigration.Phase.DONE, st!!.phase)
        assertTrue(st.target.isNotEmpty())
        assertEquals(CacheMigration.stateFile(t).absolutePath, File(t.parentFile, "comics.migrate").absolutePath)
        assertTrue(s.absolutePath.isNotEmpty())
    }
}
