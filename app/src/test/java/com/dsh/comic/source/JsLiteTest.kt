package com.dsh.comic.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * 对齐 comic-forge `engine/test/js_lite_test.dart`（7 + 2 项）。
 *
 * ⚠ 这些用例验的是**静态子集**语义，所以必须先卸掉真 JS 引擎
 * （`JsRuntime.evaluator` 是进程级单例，别的测试类装上 Rhino 后会改变这里的预期）。
 */
class JsLiteTest {

    @Before
    fun detachJsEngine() {
        JsRuntime.install(null)
    }

    @Test
    fun bilibiliListBlock_staticDefault_ifRemoved_unparseableVarSkipped() {
        val js = "var json=JSON.parse(result);\n" +
                "var out='\$.data.list.*|\$.data.*';\n" +
                "if(json.data.list&&json.data.list.length==0){\n" +
                "out=undefined;\n" +
                "}\n" +
                "out\n"
        assertEquals("\$.data.list.*|\$.data.*", JsLite.eval(js))
    }

    @Test
    fun resultConcat_bilibiliDetailUrlTemplate() {
        val js = "'https://manga.bilibili.com/twirp/comic.v1.Comic/ComicDetail" +
                "?device=h5&platform=h5@{\"comic_id\":'+result+'}@PostJson'\n"
        assertEquals(
            "https://manga.bilibili.com/twirp/comic.v1.Comic/ComicDetail" +
                    "?device=h5&platform=h5@{\"comic_id\":30956}@PostJson",
            JsLite.eval(js, "30956")
        )
    }

    @Test
    fun multiPartConcat_withNumericLiteral() {
        assertEquals("aXb1", JsLite.eval("'a'+result+'b'+1", "X"))
    }

    @Test
    fun unknownDependency_javaAjax_returnsNull() {
        assertNull(JsLite.eval("java.ajax('https://x/y')"))
    }

    @Test
    fun concatNeedingResult_withoutResult_returnsNull() {
        assertNull(JsLite.eval("'a'+result"))
    }

    @Test
    fun commentsStripped() {
        val js = "// comment\nvar out='\$.a';\nout // tail"
        assertEquals("\$.a", JsLite.eval(js))
    }

    @Test
    fun doubleSlashInUrl_notTreatedAsComment() {
        assertEquals("https://x.com/a1", JsLite.eval("'https://x.com/a'+result", "1"))
    }

    @Test
    fun normalizeJsonPathLiteral_starAndSinglePipe() {
        assertEquals(
            "\$.data.list[*]||\$.data[*]",
            JsLite.normalizeJsonPathLiteral("\$.data.list.*|\$.data.*")
        )
    }

    @Test
    fun normalizeJsonPathLiteral_nonJsonPathPassthrough() {
        assertEquals("https://x.com", JsLite.normalizeJsonPathLiteral("https://x.com"))
    }
}
