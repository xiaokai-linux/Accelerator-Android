package com.accelerator.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯 JVM 单元测试：不依赖 Android 框架，直接 `gradlew testDebugUnitTest` 即可跑。
 *
 * 覆盖两块最容易出错、也最贴近 FastGithub 语义的逻辑：
 *   1. 域名通配匹配（DomainPattern）
 *   2. HTTP 请求头解析（CONNECT / 绝对 URI / Host 头）
 */
class DomainCatalogTest {

    @Test
    fun `命中 GitHub 主干域名`() {
        assertTrue(DomainCatalog.shouldAccelerate("github.com"))
        assertTrue(DomainCatalog.shouldAccelerate("api.github.com"))
        assertTrue(DomainCatalog.shouldAccelerate("codeload.github.com"))
        assertTrue(DomainCatalog.shouldAccelerate("objects.githubusercontent.com"))
        assertTrue(DomainCatalog.shouldAccelerate("user-images.githubusercontent.com"))
        assertTrue(DomainCatalog.shouldAccelerate("github.githubassets.com"))
        assertTrue(DomainCatalog.shouldAccelerate("foo.github.io"))
    }

    @Test
    fun `星号不跨点 与 FastGithub 一致`() {
        // 单层星号不跨点：xxx.githubusercontent.com 由 *.githubusercontent.com 命中
        assertTrue(DomainCatalog.shouldAccelerate("avatars.githubusercontent.com"))
        // 多层域名要显式写 *.*.xxx，否则不命中
        assertTrue(DomainCatalog.shouldAccelerate("user-images.githubusercontent.com"))
        // 三层以上仍未命中（与 FastGithub 的语义一致，需要再加规则）
        assertFalse(DomainCatalog.shouldAccelerate("a.b.c.githubusercontent.com"))
        assertFalse(DomainCatalog.shouldAccelerate("www.baidu.com"))
    }

    @Test
    fun `无关域名不命中`() {
        assertFalse(DomainCatalog.shouldAccelerate("google.com"))
        assertFalse(DomainCatalog.shouldAccelerate("baidu.com"))
        assertFalse(DomainCatalog.shouldAccelerate("github.com.evil.cn"))
        assertFalse(DomainCatalog.shouldAccelerate(""))
    }

    @Test
    fun `永远直连优先于加速清单`() {
        assertFalse(DomainCatalog.shouldAccelerate("localhost"))
        assertFalse(DomainCatalog.shouldAccelerate("nas.lan"))
        assertFalse(DomainCatalog.shouldAccelerate("connectivitycheck.gstatic.com"))
        assertFalse(DomainCatalog.shouldAccelerate("www.android.com"))
    }

    @Test
    fun `大小写与结尾点归一化`() {
        assertTrue(DomainCatalog.shouldAccelerate("API.GitHub.COM"))
        assertTrue(DomainCatalog.shouldAccelerate("github.com."))
        // "github.com.evil.cn" 的段数是 4，与任何 2 段规则都不匹配
        assertFalse(DomainCatalog.shouldAccelerate("github.com.evil.cn"))
    }
}

class HttpHeadParserTest {

    @Test
    fun `CONNECT 解析`() {
        val head = "CONNECT github.com:443 HTTP/1.1\r\nHost: github.com:443\r\n\r\n"
        val t = HttpHeadParser.parseTarget(head)
        assertEquals("github.com", t?.host)
        assertEquals(443, t?.port)
    }

    @Test
    fun `绝对 URI 解析`() {
        val head = "GET http://github.com/a/b?x=1 HTTP/1.1\r\nHost: github.com\r\n\r\n"
        val t = HttpHeadParser.parseTarget(head)
        assertEquals("github.com", t?.host)
        assertEquals(80, t?.port)
    }

    @Test
    fun `仅 Host 头解析`() {
        val head = "GET /repos HTTP/1.1\r\nHost: api.github.com\r\n\r\n"
        val t = HttpHeadParser.parseTarget(head)
        assertEquals("api.github.com", t?.host)
        assertEquals(80, t?.port)
    }

    @Test
    fun `非法请求返回 null`() {
        assertNull(HttpHeadParser.parseTarget("GET /\r\n\r\n"))
    }

    @Test
    fun `IPv6 字面量`() {
        val t = HttpHeadParser.parseTarget("CONNECT [::1]:8080 HTTP/1.1\r\n\r\n")
        assertEquals("::1", t?.host)
        assertEquals(8080, t?.port)
    }
}
