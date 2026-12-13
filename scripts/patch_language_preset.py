# -*- coding: utf-8 -*-
"""规则预设：excludeTagPrefixes（如 language:）硬拒 + 规则 4/5 画库化。"""
import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[1]
WEB = ROOT / "anotherviewer-web/src/main/java/com/hippo/anotherviewer/web"


def patch(path, old, new, count=1):
    p = pathlib.Path(path)
    text = p.read_text(encoding="utf-8")
    assert text.count(old) >= count, f"anchor missing in {p}: {old[:80]!r}"
    text = text.replace(old, new, count)
    p.write_text(text, encoding="utf-8")
    print("patched", p.name)


def patch_params():
    path = WEB / "dto/SubscriptionDto.kt"
    p = pathlib.Path(path)
    text = p.read_text(encoding="utf-8")
    old = '''    /** 标签命名空间「排除」谓词：simpleTags 须不含这些标签。 */
    val excludeTags: List<String> = emptyList(),
'''
    new = '''    /** 标签命名空间「排除」谓词：simpleTags 须不含这些标签。 */
    val excludeTags: List<String> = emptyList(),
    /**
     * 标签**前缀**排除（预设规范用）：任一 simpleTags 以这些前缀开头即硬拒，
     * 如 `["language:"]` = 只收不带语言标签的原画集/CG 包，不碰英文/日文等
     * 带语言的资源。
     *
     * 与 [excludeTags] 一样属于「显式排除」：即便规则设置了 [expr]，本谓词
     * 也在表达式之前生效，表达式只能决定“要不要”，不能推翻排除。只对列表
     * 可见标签生效——标签预览缺席不代表没有，因此不会把它判成 AMBIGUOUS。
     */
    val excludeTagPrefixes: List<String> = emptyList(),
'''
    assert text.count(old) == 1
    text = text.replace(old, new, 1)
    p.write_text(text, encoding="utf-8")
    print("patched SubscriptionDto")


def patch_engine():
    path = WEB / "service/SubscriptionRuleEngine.kt"
    p = pathlib.Path(path)
    text = p.read_text(encoding="utf-8")

    old_doc = ''' * 1. REJECT 类谓词（硬信号明确不符即拒）：category 位掩码不符、titleRegex
 *    不匹配（含标题缺失）、uploader 不符、excludeTags 命中、language 明确
'''
    new_doc = ''' * 1. REJECT 类谓词（硬信号明确不符即拒）：category 位掩码不符、titleRegex
 *    不匹配（含标题缺失）、uploader 不符、excludeTags 命中、excludeTagPrefixes
 *    命中（如 `language:` 前缀 = 只收原画/CG，不碰带语言的资源）、language 明确
'''
    assert text.count(old_doc) == 1
    text = text.replace(old_doc, new_doc, 1)

    old_expr = '''        // ── 逻辑表达式（设置时取代扁平谓词）──'''
    new_expr = '''        // ── 标签前缀硬拒（预设规范：如只收原画/CG、不收带语言标签的内容）──
        // 与拉黑同级、先于表达式：expr 只能决定“要不要”，不能推翻显式排除。
        // 只对列表可见标签生效（预览缺席不等于没有，因此不产生 AMBIGUOUS）。
        val previewTags: List<String> = candidate.simpleTags?.toList().orEmpty()
        if (params.excludeTagPrefixes.any { it.isNotBlank() }) {
            val hit = previewTags.firstOrNull { tag ->
                params.excludeTagPrefixes.any { prefix ->
                    prefix.trim().isNotEmpty() && tag.startsWith(prefix.trim(), ignoreCase = true)
                }
            }
            if (hit != null) {
                return Verdict(RuleVerdict.REJECT, "excluded tag prefix present: '$hit'")
            }
            accepts += "no excluded tag prefixes"
        }

        // ── 逻辑表达式（设置时取代扁平谓词）──'''
    assert text.count(old_expr) == 1
    text = text.replace(old_expr, new_expr, 1)
    p.write_text(text, encoding="utf-8")
    print("patched SubscriptionRuleEngine")


def patch_test():
    path = ROOT / "anotherviewer-web/src/test/java/com/hippo/anotherviewer/web/service/SubscriptionRuleEngineTest.kt"
    p = pathlib.Path(path)
    text = p.read_text(encoding="utf-8")

    old_import = '''import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
'''
    new_import = '''import com.hippo.anotherviewer.web.dto.Predicate
import com.hippo.anotherviewer.web.dto.RuleExpr
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
'''
    assert text.count(old_import) == 1
    text = text.replace(old_import, new_import, 1)

    old_tail = '''    @Test
    fun `empty block snapshot leaves everything unchanged`() {'''
    new_tail = '''    // ── 标签前缀预设（language:）──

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
    fun `empty block snapshot leaves everything unchanged`() {'''
    assert text.count(old_tail) == 1
    text = text.replace(old_tail, new_tail, 1)
    p.write_text(text, encoding="utf-8")
    print("patched SubscriptionRuleEngineTest")


if __name__ == "__main__":
    patch_params()
    patch_engine()
    patch_test()
