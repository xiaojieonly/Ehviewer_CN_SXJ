package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * 规则引擎纯谓词测试（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.3 point 1）。
 *
 * 无 mock：SubscriptionRuleEngine.evaluate 是纯函数，直接构造 core GalleryInfo
 * 与 SubscriptionRuleParams 断言 ACCEPT/REJECT/AMBIGUOUS 三分支。
 */
class SubscriptionRuleEngineTest {

    private lateinit var engine: SubscriptionRuleEngine

    @BeforeEach
    fun setUp() {
        engine = SubscriptionRuleEngine()
    }

    private fun gallery(
        gid: Long = 1L,
        title: String? = "Some Gallery",
        titleJpn: String? = null,
        category: Int = 0,
        uploader: String? = "artist",
        rating: Float = 0f,
        simpleTags: Array<String>? = null,
        simpleLanguage: String? = null,
    ) = GalleryInfo().apply {
        this.gid = gid
        this.title = title
        this.titleJpn = titleJpn
        this.category = category
        this.uploader = uploader
        this.rating = rating
        this.simpleTags = simpleTags
        this.simpleLanguage = simpleLanguage
    }

    // ── 无谓词：纯拉取流 ──

    @Test
    fun `empty params accepts everything`() {
        val verdict = engine.evaluate(gallery(), SubscriptionRuleParams())
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    // ── category 位掩码 ──

    @Test
    fun `category excluded by mask rejects`() {
        // MISC=1 在排除位上；候选 category=1 → REJECT。
        val verdict = engine.evaluate(
            gallery(category = 1),
            SubscriptionRuleParams(category = 1),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `category not in mask passes`() {
        // 排除 MISC=1；候选 category=4（MANGA）→ 不因 category 拒。
        val verdict = engine.evaluate(
            gallery(category = 4),
            SubscriptionRuleParams(category = 1),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    // ── minRating ──

    @Test
    fun `rating below minRating rejects`() {
        val verdict = engine.evaluate(
            gallery(rating = 2.5f),
            SubscriptionRuleParams(minRating = 4),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `rating at or above minRating passes`() {
        val verdict = engine.evaluate(
            gallery(rating = 4.0f),
            SubscriptionRuleParams(minRating = 4),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    // ── keyword ──

    @Test
    fun `keyword hit in title accepts`() {
        val verdict = engine.evaluate(
            gallery(title = "VOCALOID Original Album"),
            SubscriptionRuleParams(keyword = "vocaloid"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    @Test
    fun `keyword hit in titleJpn accepts`() {
        val verdict = engine.evaluate(
            gallery(title = "Some Gallery", titleJpn = "ボーカルロイド"),
            SubscriptionRuleParams(keyword = "ボーカルロイド"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    @Test
    fun `keyword miss with titles present rejects`() {
        val verdict = engine.evaluate(
            gallery(title = "Unrelated Title"),
            SubscriptionRuleParams(keyword = "vocaloid"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `keyword miss without any titles is ambiguous`() {
        val verdict = engine.evaluate(
            gallery(title = null, titleJpn = null),
            SubscriptionRuleParams(keyword = "vocaloid"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.AMBIGUOUS, verdict.verdict)
    }

    // ── uploader ──

    @Test
    fun `uploader mismatch rejects`() {
        val verdict = engine.evaluate(
            gallery(uploader = "someone-else"),
            SubscriptionRuleParams(uploader = "artist"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `uploader match case-insensitive accepts`() {
        val verdict = engine.evaluate(
            gallery(uploader = "Artist"),
            SubscriptionRuleParams(uploader = "artist"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    // ── includeTags / excludeTags ──

    @Test
    fun `includeTags all present accepts`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("language:english", "big breasts")),
            SubscriptionRuleParams(includeTags = listOf("language:english")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    @Test
    fun `includeTags missing is ambiguous not reject`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("language:english")),
            SubscriptionRuleParams(includeTags = listOf("language:english", "netorare")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.AMBIGUOUS, verdict.verdict)
    }

    @Test
    fun `excludeTags hit rejects`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("large breasts")),
            SubscriptionRuleParams(excludeTags = listOf("large breasts")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `excludeTags absent passes`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("small breasts")),
            SubscriptionRuleParams(excludeTags = listOf("large breasts")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    // ── titleRegex ──

    @Test
    fun `titleRegex match accepts`() {
        val verdict = engine.evaluate(
            gallery(title = "Original Vocaloid Album 2026"),
            SubscriptionRuleParams(titleRegex = "^Original .* Album"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    @Test
    fun `titleRegex mismatch rejects`() {
        val verdict = engine.evaluate(
            gallery(title = "Doujinshi Compilation"),
            SubscriptionRuleParams(titleRegex = "^Original"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `titleRegex with missing title rejects`() {
        val verdict = engine.evaluate(
            gallery(title = null),
            SubscriptionRuleParams(titleRegex = "^Original"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    // ── language（generateSLang 推断） ──

    @Test
    fun `language from tags match accepts`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("language:english", "sole female")),
            SubscriptionRuleParams(language = "EN"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    @Test
    fun `language from tags mismatch rejects`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("language:chinese")),
            SubscriptionRuleParams(language = "EN"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `language tag outside S_LANG_TAGS is ambiguous`() {
        // S_LANG_TAGS 只覆盖 14 种语言（无日语）；language:japanese 推断不出
        // → 信息不足 → AMBIGUOUS（而非 REJECT）。
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("language:japanese")),
            SubscriptionRuleParams(language = "EN"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.AMBIGUOUS, verdict.verdict)
    }

    @Test
    fun `language from title inference match accepts`() {
        // 无语言标签，标题含 (English) 推断 → EN。
        val verdict = engine.evaluate(
            gallery(title = "Some Gallery (English)"),
            SubscriptionRuleParams(language = "EN"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    @Test
    fun `language unknown is ambiguous`() {
        // 无语言标签、标题无语言线索 → 推断不出 → AMBIGUOUS。
        val verdict = engine.evaluate(
            gallery(title = "Mystery Gallery", simpleTags = arrayOf("sole female")),
            SubscriptionRuleParams(language = "EN"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.AMBIGUOUS, verdict.verdict)
    }

    @Test
    fun `language explicit simpleLanguage wins`() {
        val verdict = engine.evaluate(
            gallery(simpleLanguage = "ZH", simpleTags = arrayOf("language:english")),
            SubscriptionRuleParams(language = "ZH"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    // ── 组合谓词 ──

    @Test
    fun `combined predicates all pass accept`() {
        val verdict = engine.evaluate(
            gallery(
                title = "Vocaloid Album (English)",
                category = 4,
                uploader = "artist",
                rating = 4.5f,
                simpleTags = arrayOf("language:english", "original"),
            ),
            SubscriptionRuleParams(
                keyword = "vocaloid",
                category = 1, // 只排除 MISC，候选 MANGA 不在排除位
                uploader = "ARTIST",
                minRating = 4,
                language = "EN",
                includeTags = listOf("language:english"),
                excludeTags = listOf("netorare"),
            ),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    @Test
    fun `hard reject wins over passing accepts`() {
        // rating 不符（硬拒）优先于 keyword 命中（通过项）。
        val verdict = engine.evaluate(
            gallery(title = "Vocaloid Album", rating = 1.0f),
            SubscriptionRuleParams(keyword = "vocaloid", minRating = 4),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }
}