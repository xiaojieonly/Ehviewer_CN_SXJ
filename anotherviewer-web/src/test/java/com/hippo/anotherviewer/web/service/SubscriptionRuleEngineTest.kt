package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.web.dto.Predicate
import com.hippo.anotherviewer.web.dto.RuleExpr
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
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

    // ── 标签的命名空间写法（列表解析器输出 `female:yuri` 这种带前缀的串） ──

    @Test
    fun `bare excludeTags matches namespaced tag`() {
        // 用户只会写 netorare，站点给的是 misc:netorare——必须命中。
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("language:chinese", "misc:netorare")),
            SubscriptionRuleParams(excludeTags = listOf("netorare")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `bare excludeTags is case insensitive`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("female:yuri")),
            SubscriptionRuleParams(excludeTags = listOf("YURI")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `namespaced excludeTags does not match other namespace`() {
        // `character:yuri` 与 `female:yuri` 同名不同义，带冒号的写法必须全串相等。
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("character:yuri")),
            SubscriptionRuleParams(excludeTags = listOf("female:yuri")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    @Test
    fun `bare includeTags matches namespaced tag`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("language:chinese", "female:futanari")),
            SubscriptionRuleParams(includeTags = listOf("futanari")),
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
    fun `language accepts readable name and matches`() {
        // 表单以前给的是可读名（chinese），必须归一化到 ZH 再比，否则永不等。
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("language:chinese")),
            SubscriptionRuleParams(language = "chinese"),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    @Test
    fun `language readable name mismatch still rejects`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("language:chinese")),
            SubscriptionRuleParams(language = "english"),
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
    fun `language from title inference match accepts`() {        // 无语言标签，标题含 (English) 推断 → EN。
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

    @Test
    fun `chinese only plus four exclusions rejects every unwanted case`() {
        // 用户的原场景：「每天要最新的中文本子，但不想看女同、男同、NTR、R18G」。
        val params = SubscriptionRuleParams(
            language = "chinese",
            excludeTags = listOf("yuri", "yaoi", "netorare", "guro"),
        )
        val wanted = engine.evaluate(
            gallery(simpleTags = arrayOf("language:chinese", "misc:full color")),
            params,
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, wanted.verdict, "wanted")
        for (bad in listOf("female:yuri", "male:yaoi", "misc:netorare", "misc:guro")) {
            val verdict = engine.evaluate(
                gallery(simpleTags = arrayOf("language:chinese", bad)),
                params,
            )
            assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict, bad)
        }
    }

    // ── 移动端拉黑（Android SiteFilter 四模式，经 sync 上行到 filter 表）──

    @Test
    fun `blocked uploader rejects even when the rule has no predicates`() {
        val verdict = engine.evaluate(
            gallery(uploader = "Bad Artist"),
            SubscriptionRuleParams(),
            BlockedFilters(uploaders = listOf("bad artist")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
        assertTrue(verdict.reason.contains("blocked uploader"))
    }

    @Test
    fun `blocked uploader matches case-insensitively`() {
        val verdict = engine.evaluate(
            gallery(uploader = "BAD ARTIST"),
            SubscriptionRuleParams(),
            BlockedFilters(uploaders = listOf("bad artist")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `blocked title matches as a substring like Android MODE_TITLE`() {
        // Android 侧是 title.toLowerCase().contains(filter) —— 不是全串相等。
        val verdict = engine.evaluate(
            gallery(title = "Some Ugly Compilation"),
            SubscriptionRuleParams(),
            BlockedFilters(titles = listOf("ugly")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `blocked bare tag matches any namespace`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("female:yuri")),
            SubscriptionRuleParams(),
            BlockedFilters(tags = listOf("yuri")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `blocked namespaced tag does not hit a different namespace`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("character:yuri")),
            SubscriptionRuleParams(),
            BlockedFilters(tags = listOf("female:yuri")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    @Test
    fun `blocked tag namespace rejects every tag under it`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("language:chinese", "female:futanari")),
            SubscriptionRuleParams(),
            BlockedFilters(tagNamespaces = listOf("female")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
        assertTrue(verdict.reason.contains("namespace 'female'"))
    }

    @Test
    fun `block wins over an otherwise accepting rule`() {
        // 规则的全部正向谓词都过，拉黑仍须硬拒：拉黑是比规则更高的优先级。
        val verdict = engine.evaluate(
            gallery(title = "Vocaloid Album (English)", uploader = "bad", simpleTags = arrayOf("language:english")),
            SubscriptionRuleParams(keyword = "vocaloid", language = "EN"),
            BlockedFilters(uploaders = listOf("bad")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    // ── 标签前缀预设（language:）──

    @Test
    fun `excludeTagPrefixes rejects visible language tag even when expr accepts`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("male:tomgirl", "language:english")),
            SubscriptionRuleParams(
                excludeTagPrefixes = listOf("language:"),
                expr = RuleExpr.Pred(Predicate.Tag("male:tomgirl")),
            ),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
        assertTrue(verdict.reason.contains("language:english"))
    }

    @Test
    fun `excludeTagPrefixes lets art gallery through when no language tag`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("male:tomgirl", "parody:original")),
            SubscriptionRuleParams(
                excludeTagPrefixes = listOf("language:"),
                expr = RuleExpr.Pred(Predicate.Tag("male:tomgirl")),
            ),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
    }

    @Test
    fun `excludeTagPrefixes is case insensitive and ignores blank prefixes`() {
        val verdict = engine.evaluate(
            gallery(simpleTags = arrayOf("Language:Japanese")),
            SubscriptionRuleParams(excludeTagPrefixes = listOf(" ", "language:")),
        )
        assertEquals(SubscriptionRuleEngine.RuleVerdict.REJECT, verdict.verdict)
    }

    @Test
    fun `empty block snapshot leaves everything unchanged`() {
        val verdict = engine.evaluate(gallery(), SubscriptionRuleParams(), BlockedFilters.NONE)
        assertEquals(SubscriptionRuleEngine.RuleVerdict.ACCEPT, verdict.verdict)
        assertFalse(verdict.reason.contains("not blocked"), "无拉黑时不该出现拉黑通过项")
    }
}