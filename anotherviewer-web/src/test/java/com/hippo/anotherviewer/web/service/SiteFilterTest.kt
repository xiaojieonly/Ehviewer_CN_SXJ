package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteFilter
import com.hippo.anotherviewer.client.data.GalleryInfo
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * 全局拉黑过滤（2026-12-06「用户手动 block 具有最高优先级且是全局性的」）。
 *
 * 被测的是 core [SiteFilter]——它是 `SiteEngine.fillGalleryList` 列表路径上那个
 * 过滤器单例的真实现（此前是恒真桩）。语义对齐 Android `client/SiteFilter.java`：
 * 标题子串、上传者精确（大小写不敏感）、标签裸名跨命名空间 / 带冒号全串、
 * 命名空间前缀。
 *
 * 这条路径覆盖所有站点来源的列表：搜索、首页最新、热门、订阅刷新。**详情页 /
 * 图片页不经过它**，所以按链接直接打开某部作品永远不受影响——这是有意的。
 */
class SiteFilterTest {

    private fun gallery(
        title: String? = "Some Gallery",
        uploader: String? = null,
        tags: Array<String>? = null,
    ) = GalleryInfo().apply {
        gid = 1L
        this.title = title
        this.uploader = uploader
        this.simpleTags = tags
    }

    @BeforeEach
    fun setUp() {
        SiteFilter.reset()
    }

    @AfterEach
    fun tearDown() {
        // 结果是全局静态状态，跑完必须复原，否则会污染同 JVM 的其它测试。
        SiteFilter.reset()
    }

    private fun rule(mode: Int, text: String) = SiteFilter.Rule(mode, text)

    private fun installRules(vararg rules: SiteFilter.Rule) {
        SiteFilter.install(rules.toList())
    }

    // ── 默认状态：什么都没装 ──

    @Test
    fun `no rules keeps every gallery`() {
        val info = gallery(title = "Anything", uploader = "anyone", tags = arrayOf("female:yuri"))
        assertTrue(SiteFilter.getInstance().filterGalleryInfo(info))
    }

    @Test
    fun `reset drops previously installed rules`() {
        installRules(rule(SiteFilter.MODE_UPLOADER, "bad"))
        assertFalse(SiteFilter.getInstance().filterUploader(gallery(uploader = "bad")))
        SiteFilter.reset()
        assertTrue(SiteFilter.getInstance().filterUploader(gallery(uploader = "bad")))
    }

    // ── 上传者（MODE_UPLOADER）──

    @Test
    fun `blocked uploader is rejected case-insensitively`() {
        installRules(rule(SiteFilter.MODE_UPLOADER, "BadArtist"))
        assertFalse(SiteFilter.getInstance().filterUploader(gallery(uploader = "badartist")))
        assertFalse(SiteFilter.getInstance().filterUploader(gallery(uploader = "BADARTIST")))
    }

    @Test
    fun `uploader match is exact not substring`() {
        // Android 用 equals：拉黑 "bad" 不该连 "bad-artist-2" 一起挡。
        installRules(rule(SiteFilter.MODE_UPLOADER, "bad"))
        assertTrue(SiteFilter.getInstance().filterUploader(gallery(uploader = "bad-artist-2")))
    }

    @Test
    fun `missing uploader is not a match`() {
        installRules(rule(SiteFilter.MODE_UPLOADER, "bad"))
        assertTrue(SiteFilter.getInstance().filterUploader(gallery(uploader = null)))
    }

    // ── 标题（MODE_TITLE）──

    @Test
    fun `blocked title matches as substring`() {
        installRules(rule(SiteFilter.MODE_TITLE, "ugly"))
        assertFalse(SiteFilter.getInstance().filterTitle(gallery(title = "Some Ugly Compilation")))
    }

    @Test
    fun `title match is case-insensitive both ways`() {
        installRules(rule(SiteFilter.MODE_TITLE, "UGLY"))
        assertFalse(SiteFilter.getInstance().filterTitle(gallery(title = "ugly thing")))
    }

    @Test
    fun `missing title is not a match`() {
        installRules(rule(SiteFilter.MODE_TITLE, "ugly"))
        assertTrue(SiteFilter.getInstance().filterTitle(gallery(title = null)))
    }

    // ── 标签（MODE_TAG）──

    @Test
    fun `bare blocked tag matches any namespace`() {
        // 用户不会记得 netorare 挂在 misc 下。
        installRules(rule(SiteFilter.MODE_TAG, "netorare"))
        assertFalse(SiteFilter.getInstance().filterTag(gallery(tags = arrayOf("misc:netorare"))))
    }

    @Test
    fun `namespaced blocked tag requires the same namespace`() {
        installRules(rule(SiteFilter.MODE_TAG, "female:yuri"))
        assertFalse(SiteFilter.getInstance().filterTag(gallery(tags = arrayOf("female:yuri"))))
        assertTrue(
            SiteFilter.getInstance().filterTag(gallery(tags = arrayOf("character:yuri"))),
            "同名不同命名空间不该误伤",
        )
    }

    @Test
    fun `gallery without tags is not a tag match`() {
        installRules(rule(SiteFilter.MODE_TAG, "netorare"))
        assertTrue(SiteFilter.getInstance().filterTag(gallery(tags = null)))
    }

    // ── 命名空间（MODE_TAG_NAMESPACE）──

    @Test
    fun `blocked namespace rejects every tag under it`() {
        installRules(rule(SiteFilter.MODE_TAG_NAMESPACE, "female"))
        assertFalse(
            SiteFilter.getInstance().filterTagNamespace(
                gallery(tags = arrayOf("language:chinese", "female:futanari")),
            ),
        )
    }

    @Test
    fun `namespace match requires the prefix not a substring`() {
        installRules(rule(SiteFilter.MODE_TAG_NAMESPACE, "male"))
        assertTrue(
            SiteFilter.getInstance().filterTagNamespace(gallery(tags = arrayOf("female:yuri"))),
            "female 不是 male 命名空间",
        )
    }

    // ── needTags：标签类规则才需要补拉 gdata ──

    @Test
    fun `needTags only when a tag or namespace rule exists`() {
        assertFalse(SiteFilter.getInstance().needTags())
        installRules(rule(SiteFilter.MODE_TITLE, "ugly"))
        assertFalse(SiteFilter.getInstance().needTags())
        installRules(rule(SiteFilter.MODE_TAG, "yuri"))
        assertTrue(SiteFilter.getInstance().needTags())
        installRules(rule(SiteFilter.MODE_TAG_NAMESPACE, "female"))
        assertTrue(SiteFilter.getInstance().needTags())
    }

    // ── 组合 ──

    @Test
    fun `any single predicate rejects the whole gallery`() {
        installRules(
            rule(SiteFilter.MODE_UPLOADER, "bad"),
            rule(SiteFilter.MODE_TAG, "netorare"),
        )
        assertFalse(SiteFilter.getInstance().filterGalleryInfo(gallery(uploader = "bad")))
        assertFalse(
            SiteFilter.getInstance().filterGalleryInfo(gallery(tags = arrayOf("misc:netorare"))),
        )
        assertTrue(SiteFilter.getInstance().filterGalleryInfo(gallery(uploader = "good", tags = arrayOf("misc:full color"))))
    }
}
