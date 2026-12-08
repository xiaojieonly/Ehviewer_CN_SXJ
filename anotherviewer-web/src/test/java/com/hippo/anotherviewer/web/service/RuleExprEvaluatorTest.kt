package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteConfig
import com.hippo.anotherviewer.client.data.GalleryInfo
// dto.* 同时覆盖 RuleExpr/Predicate 与 validate；若 Tri/ExprResult 落在本包
// （web.service，与测试同包）则无需 import——两种放置都能编译。
import com.hippo.anotherviewer.web.dto.*
import com.hippo.anotherviewer.web.service.RuleExprEvaluator.Tri
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * 三值（Kleene）规则表达式求值器测试。
 *
 * 无 mock：evaluate / evaluateWithReason / validate 都是纯函数，直接构造 core
 * [GalleryInfo] 与表达式断言 TRUE/FALSE/UNKNOWN。
 *
 * 三值语义存在的理由：列表解析出来的候选经常缺字段（simpleTags 为 null、
 * title 为 null）。缺字段时谓词只能判「不知道」，不能退化成 FALSE——
 * 否则 `not(tag ntr)` 会把所有无标签候选判成 TRUE，反向放行本该拦下的东西。
 * 因此 [truth] 用同一份候选构造三个探针：命中标签为 TRUE、存在标签但不含
 * 该名为 FALSE、标题全缺为 UNKNOWN。
 */
class RuleExprEvaluatorTest {

    private lateinit var evaluator: RuleExprEvaluator

    @BeforeEach
    fun setUp() {
        // 与 SubscriptionRuleEngineTest 同一写法：假定 RuleExprEvaluator 是可实例化的
        // class（Spring @Component）。若实现改成 object，这里改成
        // `evaluator = RuleExprEvaluator` 即可。
        evaluator = RuleExprEvaluator()
    }

    // ── 夹具：候选与表达式 ──

    private fun gallery(
        gid: Long = 1L,
        title: String? = "Some Gallery",
        titleJpn: String? = null,
        category: Int = 0,
        uploader: String? = "artist",
        rating: Float = 0f,
        pages: Int = 0,
        simpleTags: Array<String>? = null,
        simpleLanguage: String? = null,
    ) = GalleryInfo().apply {
        this.gid = gid
        this.title = title
        this.titleJpn = titleJpn
        this.category = category
        this.uploader = uploader
        this.rating = rating
        this.pages = pages
        this.simpleTags = simpleTags
        this.simpleLanguage = simpleLanguage
    }

    private fun and(vararg of: RuleExpr): RuleExpr = RuleExpr.And(of.toList())

    private fun or(vararg of: RuleExpr): RuleExpr = RuleExpr.Or(of.toList())

    private fun not(of: RuleExpr): RuleExpr = RuleExpr.Not(of)

    private fun tag(value: String): RuleExpr = RuleExpr.Pred(Predicate.Tag(value))

    private fun title(value: String): RuleExpr = RuleExpr.Pred(Predicate.Title(value))

    private fun regex(value: String): RuleExpr = RuleExpr.Pred(Predicate.TitleRegex(value))

    private fun uploader(value: String): RuleExpr = RuleExpr.Pred(Predicate.Uploader(value))

    private fun category(mask: Int): RuleExpr = RuleExpr.Pred(Predicate.Category(mask))

    private fun minRating(value: Float): RuleExpr = RuleExpr.Pred(Predicate.MinRating(value))

    private fun language(value: String): RuleExpr = RuleExpr.Pred(Predicate.Language(value))

    private fun pages(min: Int, max: Int): RuleExpr = RuleExpr.Pred(Predicate.Pages(min, max))

    /** 真值表夹具：有标签（Tag 可真可假）、无标题（Title 未知）。 */
    private fun triCandidate() = gallery(
        title = null,
        titleJpn = null,
        simpleTags = arrayOf("misc:$TRUE_TAG"),
    )

    /** 单个谓词表达式，在本测试用的候选上恰好给出指定真值。 */
    private fun truth(t: Tri): RuleExpr = when (t) {
        Tri.TRUE -> tag(TRUE_TAG)
        Tri.FALSE -> tag(FALSE_TAG)
        Tri.UNKNOWN -> title(ABSENT_TITLE)
    }

    // ── 探针自检：真值表的三个输入确实可控 ──

    @Test
    fun `truth probes produce the three values on one candidate`() {
        val candidate = triCandidate()
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(candidate, tag(TRUE_TAG)),
            "TRUE 探针：候选含 misc:$TRUE_TAG，tag($TRUE_TAG) 应为 TRUE",
        )
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(candidate, tag(FALSE_TAG)),
            "FALSE 探针：候选有标签但不含 $FALSE_TAG → FALSE",
        )
        assertEquals(
            Tri.UNKNOWN,
            evaluator.evaluate(candidate, title(ABSENT_TITLE)),
            "UNKNOWN 探针：title 与 titleJpn 全缺 → UNKNOWN",
        )
    }

    // ── And / Or / Not 三值真值表（全组合） ──

    @Test
    fun `And truth table covers all nine combinations`() {
        val candidate = triCandidate()
        for (a in Tri.entries) {
            for (b in Tri.entries) {
                val expected = AND_TABLE.getValue(a to b)
                assertEquals(
                    expected,
                    evaluator.evaluate(candidate, and(truth(a), truth(b))),
                    "AND($a, $b) 应为 $expected",
                )
            }
        }
    }

    @Test
    fun `Or truth table covers all nine combinations`() {
        val candidate = triCandidate()
        for (a in Tri.entries) {
            for (b in Tri.entries) {
                val expected = OR_TABLE.getValue(a to b)
                assertEquals(
                    expected,
                    evaluator.evaluate(candidate, or(truth(a), truth(b))),
                    "OR($a, $b) 应为 $expected",
                )
            }
        }
    }

    @Test
    fun `Not flips TRUE and FALSE and leaves UNKNOWN alone`() {
        val candidate = triCandidate()
        assertEquals(Tri.FALSE, evaluator.evaluate(candidate, not(truth(Tri.TRUE))), "NOT(TRUE) = FALSE")
        assertEquals(Tri.TRUE, evaluator.evaluate(candidate, not(truth(Tri.FALSE))), "NOT(FALSE) = TRUE")
        assertEquals(Tri.UNKNOWN, evaluator.evaluate(candidate, not(truth(Tri.UNKNOWN))), "NOT(UNKNOWN) = UNKNOWN")
    }

    @Test
    fun `double negation restores the original value`() {
        val candidate = triCandidate()
        for (t in Tri.entries) {
            assertEquals(t, evaluator.evaluate(candidate, not(not(truth(t)))), "NOT(NOT($t)) 应为 $t")
        }
    }

    @Test
    fun `And and Or fold over three or more arguments`() {
        val candidate = triCandidate()
        assertEquals(
            Tri.UNKNOWN,
            evaluator.evaluate(candidate, and(truth(Tri.TRUE), truth(Tri.UNKNOWN), truth(Tri.TRUE))),
            "AND(T, U, T) = U",
        )
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(candidate, and(truth(Tri.TRUE), truth(Tri.FALSE), truth(Tri.UNKNOWN))),
            "AND(T, F, U) = F",
        )
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(candidate, or(truth(Tri.FALSE), truth(Tri.TRUE), truth(Tri.UNKNOWN))),
            "OR(F, T, U) = T",
        )
        assertEquals(
            Tri.UNKNOWN,
            evaluator.evaluate(candidate, or(truth(Tri.FALSE), truth(Tri.UNKNOWN), truth(Tri.FALSE))),
            "OR(F, U, F) = U",
        )
    }

    @Test
    fun `nested And of Or composes three values`() {
        val candidate = triCandidate()
        assertEquals(
            Tri.UNKNOWN,
            evaluator.evaluate(candidate, and(truth(Tri.TRUE), or(truth(Tri.FALSE), truth(Tri.UNKNOWN)))),
            "AND(T, OR(F, U)) = AND(T, U) = U",
        )
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(candidate, and(truth(Tri.TRUE), or(truth(Tri.FALSE), truth(Tri.TRUE)))),
            "AND(T, OR(F, T)) = AND(T, T) = T",
        )
    }

    /**
     * 三值设计的关键用例：候选没有标签时，`not(tag ntr)` 必须是 UNKNOWN，
     * 绝不能是 TRUE——否则「没标签就当没 NTR」会把所有缺标签候选放进来。
     */
    @Test
    fun `Not over a missing tag is UNKNOWN never TRUE`() {
        val noTags = gallery(simpleTags = null)
        val result = evaluator.evaluate(noTags, not(tag("ntr")))
        assertEquals(Tri.UNKNOWN, result, "无标签时 NOT(tag ntr) 必须是 UNKNOWN")
        assertFalse(result == Tri.TRUE, "无标签时 NOT(tag ntr) 绝不能是 TRUE")
    }

    @Test
    fun `Not over a tag absent from a tagged candidate is TRUE`() {
        // 标签列表存在但不含 ntr → 谓词明确为 FALSE → NOT 之后才是 TRUE。
        val tagged = gallery(simpleTags = arrayOf("female:yuri", "language:chinese"))
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(tagged, not(tag("ntr"))),
            "有标签且不含 ntr 时 NOT(tag ntr) 应为 TRUE",
        )
    }

    @Test
    fun `empty tag list is still UNKNOWN`() {
        assertEquals(
            Tri.UNKNOWN,
            evaluator.evaluate(gallery(simpleTags = emptyArray<String>()), tag("ntr")),
            "空标签数组同样表示信息不足 → UNKNOWN",
        )
    }

    // ── 标签匹配与旧引擎（SubscriptionRuleEngine.matchesTag）保持一致 ──

    @Test
    fun `namespaced tag needle matches only its own namespace`() {
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(gallery(simpleTags = arrayOf("character:yuri")), tag("female:yuri")),
            "female:yuri 不该命中 character:yuri：同名不同义",
        )
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(simpleTags = arrayOf("female:yuri")), tag("female:yuri")),
            "同命名空间应命中",
        )
    }

    @Test
    fun `bare tag needle matches every namespace`() {
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(simpleTags = arrayOf("female:yuri")), tag("yuri")),
            "裸名 yuri 应命中 female:yuri",
        )
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(simpleTags = arrayOf("character:yuri")), tag("yuri")),
            "裸名 yuri 应命中 character:yuri",
        )
    }

    @Test
    fun `tag matching is case insensitive in both directions`() {
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(simpleTags = arrayOf("female:yuri")), tag("YURI")),
            "规则写大写、标签是小写也应命中",
        )
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(simpleTags = arrayOf("FEMALE:YURI")), tag("female:yuri")),
            "标签大写、规则小写也应命中",
        )
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(simpleTags = arrayOf("Female:Yuri")), tag("female:YURI")),
            "混合大小写也应命中",
        )
    }

    @Test
    fun `leading colon tag still matches the bare needle`() {
        // 列表解析器偶尔产出 ":multi-work series"（无命名空间却带前缀冒号）。
        val candidate = gallery(simpleTags = arrayOf(":multi-work series", "language:english"))
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(candidate, tag("multi-work series")),
            "裸名应穿透前导冒号命中 ':multi-work series'",
        )
    }

    // ── 叶子谓词：uploader ──

    @Test
    fun `uploader matches exactly and case-insensitively`() {
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(uploader = "artist"), uploader("artist")),
            "上传者相同应 TRUE",
        )
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(uploader = "Artist"), uploader("ARTIST")),
            "上传者匹配应大小写不敏感",
        )
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(gallery(uploader = "someone-else"), uploader("artist")),
            "上传者不同应 FALSE",
        )
    }

    @Test
    fun `uploader predicate against a missing uploader is FALSE`() {
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(gallery(uploader = null), uploader("artist")),
            "候选无上传者 → 明确不符 → FALSE（不是 UNKNOWN）",
        )
    }

    // ── 叶子谓词：title 子串 ──

    @Test
    fun `title substring hits both title and titleJpn`() {
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(title = "Vocaloid Original Album"), title("Vocaloid")),
            "应命中 title 子串",
        )
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(title = null, titleJpn = "ボーカルロイド"), title("ボーカル")),
            "应命中 titleJpn 子串",
        )
    }

    @Test
    fun `title substring miss with titles present is FALSE`() {
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(gallery(title = "Doujinshi Compilation"), title("Vocaloid")),
            "标题存在但不含关键词 → FALSE",
        )
    }

    @Test
    fun `title predicate without any title is UNKNOWN`() {
        assertEquals(
            Tri.UNKNOWN,
            evaluator.evaluate(gallery(title = null, titleJpn = null), title("Vocaloid")),
            "title 与 titleJpn 都缺 → UNKNOWN",
        )
    }

    // ── 叶子谓词：titleRegex ──

    @Test
    fun `titleRegex matches and mismatches`() {
        val candidate = gallery(title = "Original Vocaloid Album 2026")
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(candidate, regex("^Original .*Album 2026$")),
            "整串匹配应 TRUE",
        )
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(candidate, regex("^Doujinshi")),
            "不匹配应 FALSE",
        )
    }

    @Test
    fun `titleRegex with a missing title is FALSE`() {
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(gallery(title = null, titleJpn = null), regex("^Original")),
            "标题缺失时正则谓词按 FALSE 处理（沿用旧引擎语义）",
        )
    }

    @Test
    fun `invalid titleRegex returns FALSE instead of throwing`() {
        // 规则作者写坏正则是配置错误，不该炸掉整轮求值：按 FALSE 处理即可。
        val result = evaluator.evaluate(gallery(title = "Anything"), regex("("))
        assertEquals(Tri.FALSE, result, "非法正则应返回 FALSE，而不是抛出异常")
    }

    // ── 叶子谓词：category 位掩码（排除位语义） ──

    @Test
    fun `category inside the exclusion mask is FALSE`() {
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(gallery(category = 1), category(1)),
            "MISC(1) 落在排除位 → FALSE",
        )
    }

    @Test
    fun `category outside the exclusion mask is TRUE`() {
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(category = 4), category(1)),
            "MANGA(4) 不在排除位 → TRUE",
        )
    }

    // ── 叶子谓词：minRating ──

    @Test
    fun `minRating below the boundary is FALSE`() {
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(gallery(rating = 3.99f), minRating(4f)),
            "3.99 < 4 → FALSE",
        )
    }

    @Test
    fun `minRating at and above the boundary is TRUE`() {
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(rating = 4.0f), minRating(4f)),
            "恰好等于边界应 TRUE（闭区间）",
        )
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(rating = 4.5f), minRating(4f)),
            "高于边界应 TRUE",
        )
    }

    @Test
    fun `unrated candidate fails a positive minRating`() {
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(gallery(rating = 0f), minRating(4f)),
            "未评分（rating=0）且 minRating>0 → FALSE",
        )
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(gallery(rating = -1f), minRating(4f)),
            "rating<=0 一律视为未评分 → FALSE",
        )
    }

    // ── 叶子谓词：language（generateSLang 推断） ──

    @Test
    fun `language detected from tags matches`() {
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(title = null, simpleTags = arrayOf("language:english")), language("EN")),
            "language:english 推断出 EN → TRUE",
        )
    }

    @Test
    fun `language mismatch is FALSE`() {
        assertEquals(
            Tri.FALSE,
            evaluator.evaluate(gallery(title = null, simpleTags = arrayOf("language:chinese")), language("EN")),
            "推断出 ZH 与要求的 EN 不符 → FALSE",
        )
    }

    @Test
    fun `undetectable language is UNKNOWN`() {
        assertEquals(
            Tri.UNKNOWN,
            evaluator.evaluate(
                gallery(title = null, titleJpn = null, simpleTags = arrayOf("sole female")),
                language("EN"),
            ),
            "无语言标签、标题也无语言线索 → UNKNOWN",
        )
    }

    // ── 叶子谓词：pages ──

    @Test
    fun `pages within range is TRUE`() {
        assertEquals(Tri.TRUE, evaluator.evaluate(gallery(pages = 50), pages(10, 100)), "区间内应 TRUE")
        assertEquals(Tri.TRUE, evaluator.evaluate(gallery(pages = 10), pages(10, 100)), "下界含端")
        assertEquals(Tri.TRUE, evaluator.evaluate(gallery(pages = 100), pages(10, 100)), "上界含端")
    }

    @Test
    fun `pages outside range is FALSE`() {
        assertEquals(Tri.FALSE, evaluator.evaluate(gallery(pages = 5), pages(10, 100)), "低于下界 → FALSE")
        assertEquals(Tri.FALSE, evaluator.evaluate(gallery(pages = 500), pages(10, 100)), "高于上界 → FALSE")
    }

    @Test
    fun `missing page count is UNKNOWN`() {
        assertEquals(
            Tri.UNKNOWN,
            evaluator.evaluate(gallery(pages = 0), pages(10, 100)),
            "pages<=0 表示页数未知 → UNKNOWN",
        )
    }

    @Test
    fun `pages max zero means unbounded`() {
        assertEquals(
            Tri.TRUE,
            evaluator.evaluate(gallery(pages = 5000), pages(20, 0)),
            "max=0 表示只设下界：5000 页也满足",
        )
    }

    // ── 组合语义：要 A 或 B，但排除 C 或 D ──
    //
    // 结构就是「扁平的 includeTags/excludeTags 表达不了」的那个形状：允许多选
    // 成员（or）与否定组（not(or)）同时出现。用中性的标签名，避免把任何具体
    // 偏好固化进仓库。

    /** `and(or(tag a1, tag a2), not(or(tag x1, tag x2)))` */
    private fun allowOrExclude(): RuleExpr = and(
        or(tag("ns:a1"), tag("ns:a2")),
        not(or(tag("ns:x1"), tag("ns:x2"))),
    )

    @Test
    fun `allowed branch alone is TRUE`() {
        val candidate = gallery(simpleTags = arrayOf("ns:a1", "language:chinese"))
        assertEquals(Tri.TRUE, evaluator.evaluate(candidate, allowOrExclude()), "只有允许项 → TRUE")
    }

    @Test
    fun `second allowed branch also satisfies the or`() {
        val candidate = gallery(simpleTags = arrayOf("ns:a2"))
        assertEquals(Tri.TRUE, evaluator.evaluate(candidate, allowOrExclude()), "or 的第二个分支单独也应成立")
    }

    @Test
    fun `allowed plus excluded is FALSE`() {
        val candidate = gallery(simpleTags = arrayOf("ns:a1", "ns:x1"))
        assertEquals(Tri.FALSE, evaluator.evaluate(candidate, allowOrExclude()), "命中排除项 → FALSE")
    }

    @Test
    fun `excluded without any allowed tag is FALSE`() {
        val candidate = gallery(simpleTags = arrayOf("ns:x1"))
        assertEquals(Tri.FALSE, evaluator.evaluate(candidate, allowOrExclude()), "缺允许项 → FALSE")
    }

    @Test
    fun `either excluded tag triggers the not-branch`() {
        val candidate = gallery(simpleTags = arrayOf("ns:a1", "ns:x2"))
        assertEquals(Tri.FALSE, evaluator.evaluate(candidate, allowOrExclude()), "排除组的任一项都应生效")
    }

    @Test
    fun `expression over an untagged candidate is UNKNOWN`() {
        val result = evaluator.evaluate(gallery(simpleTags = null), allowOrExclude())
        assertEquals(Tri.UNKNOWN, result, "无标签时整条表达式必须是 UNKNOWN")
        assertFalse(result == Tri.TRUE, "无标签时整条表达式绝不能是 TRUE")
    }

    // ── evaluateWithReason ──

    @Test
    fun `evaluateWithReason agrees with evaluate and explains itself`() {
        val cases = listOf(
            Triple(tag("ok"), gallery(simpleTags = arrayOf("misc:ok")), Tri.TRUE),
            Triple(tag("never"), gallery(simpleTags = arrayOf("misc:other")), Tri.FALSE),
            Triple(tag("anything"), gallery(title = null, titleJpn = null, simpleTags = null), Tri.UNKNOWN),
        )
        for ((expr, candidate, expected) in cases) {
            val result = evaluator.evaluateWithReason(candidate, expr)
            assertEquals(expected, result.value, "evaluateWithReason.value 应为 $expected：$expr")
            assertEquals(expected, evaluator.evaluate(candidate, expr), "evaluate 与 evaluateWithReason 结论必须一致：$expr")
            assertTrue(result.reason.isNotBlank(), "理由不该为空（$expected）：$expr")
        }
    }

    // ── 校验器 ──

    @Test
    fun `valid expression reports no problems`() {
        val expr = and(
            tag("ns:a1"),
            not(or(tag("ns:x1"), tag("ns:x2"))),
            minRating(4f),
            pages(10, 100),
            category(1),
            language("EN"),
        )
        val problems = validate(expr)
        assertTrue(problems.isEmpty(), "合法表达式不该报问题，实际：$problems")
    }

    @Test
    fun `depth limit exceeded is reported with a path`() {
        var deep: RuleExpr = tag("ns:a1")
        repeat(12) { deep = not(deep) }
        val problems = validate(deep)
        assertTrue(problems.isNotEmpty(), "嵌套 12 层超过默认 maxDepth=8，应报问题")
        assertTrue(problems.any { it.path.isNotBlank() }, "深度问题必须带路径，实际：$problems")
        assertTrue(problems.all { it.message.isNotBlank() }, "问题描述不该为空，实际：$problems")
    }

    @Test
    fun `explicit maxDepth is honored`() {
        var expr: RuleExpr = tag("x")
        repeat(5) { expr = not(expr) }
        assertTrue(validate(expr, maxDepth = 3).isNotEmpty(), "5 层嵌套超过 maxDepth=3，应报问题")
        assertTrue(validate(expr, maxDepth = 8).isEmpty(), "默认上限 8 下 5 层嵌套应合法")
    }

    @Test
    fun `node count limit exceeded is reported`() {
        val wide = RuleExpr.And(List(40) { tag("tag-$it") })
        assertTrue(validate(wide, maxNodes = 5).isNotEmpty(), "41 个节点超过 maxNodes=5，应报问题")
        assertTrue(validate(wide).isEmpty(), "默认 maxNodes=200 下 41 个节点应合法")
    }

    @Test
    fun `empty And and Or are reported`() {
        assertTrue(validate(RuleExpr.And(emptyList())).isNotEmpty(), "空 And.of 应报问题")
        assertTrue(validate(RuleExpr.Or(emptyList())).isNotEmpty(), "空 Or.of 应报问题")
    }

    @Test
    fun `blank string values are reported`() {
        assertTrue(validate(tag("")).isNotEmpty(), "空标签值应报问题")
        assertTrue(validate(tag("   ")).isNotEmpty(), "全空白标签值应报问题")
        assertTrue(validate(title(" ")).isNotEmpty(), "全空白标题关键词应报问题")
        assertTrue(validate(uploader("")).isNotEmpty(), "空上传者应报问题")
        assertTrue(validate(language("  ")).isNotEmpty(), "全空白语言值应报问题")
    }

    @Test
    fun `invalid titleRegex is reported without throwing`() {
        val problems = validate(regex("("))
        assertTrue(problems.isNotEmpty(), "非法正则应报问题")
        assertTrue(problems.all { it.message.isNotBlank() }, "问题描述不该为空，实际：$problems")
    }

    @Test
    fun `category mask with bits above ALL_CATEGORY is reported`() {
        assertTrue(
            validate(category(SiteConfig.ALL_CATEGORY + 1)).isNotEmpty(),
            "超出 SiteConfig.ALL_CATEGORY 的位应报问题",
        )
        assertTrue(
            validate(category(SiteConfig.ALL_CATEGORY)).isEmpty(),
            "恰好是 SiteConfig.ALL_CATEGORY 的掩码应合法",
        )
    }

    private companion object {
        /** 真值表探针：候选带上 `misc:<TRUE_TAG>`，该名命中；[FALSE_TAG] 不命中。 */
        const val TRUE_TAG = "tri-true"
        const val FALSE_TAG = "tri-false"

        /** UNKNOWN 探针用的标题关键词（配合无标题候选）。 */
        const val ABSENT_TITLE = "no-such-title"

        val AND_TABLE: Map<Pair<Tri, Tri>, Tri> = mapOf(
            (Tri.TRUE to Tri.TRUE) to Tri.TRUE,
            (Tri.TRUE to Tri.FALSE) to Tri.FALSE,
            (Tri.TRUE to Tri.UNKNOWN) to Tri.UNKNOWN,
            (Tri.FALSE to Tri.TRUE) to Tri.FALSE,
            (Tri.FALSE to Tri.FALSE) to Tri.FALSE,
            (Tri.FALSE to Tri.UNKNOWN) to Tri.FALSE,
            (Tri.UNKNOWN to Tri.TRUE) to Tri.UNKNOWN,
            (Tri.UNKNOWN to Tri.FALSE) to Tri.FALSE,
            (Tri.UNKNOWN to Tri.UNKNOWN) to Tri.UNKNOWN,
        )

        val OR_TABLE: Map<Pair<Tri, Tri>, Tri> = mapOf(
            (Tri.TRUE to Tri.TRUE) to Tri.TRUE,
            (Tri.TRUE to Tri.FALSE) to Tri.TRUE,
            (Tri.TRUE to Tri.UNKNOWN) to Tri.TRUE,
            (Tri.FALSE to Tri.TRUE) to Tri.TRUE,
            (Tri.FALSE to Tri.FALSE) to Tri.FALSE,
            (Tri.FALSE to Tri.UNKNOWN) to Tri.UNKNOWN,
            (Tri.UNKNOWN to Tri.TRUE) to Tri.TRUE,
            (Tri.UNKNOWN to Tri.FALSE) to Tri.UNKNOWN,
            (Tri.UNKNOWN to Tri.UNKNOWN) to Tri.UNKNOWN,
        )
    }
}
