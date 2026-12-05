package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteConfig
import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.web.dto.SubscriptionRuleParams
import org.springframework.stereotype.Component
import java.util.regex.Pattern

/**
 * 服务端布尔规则引擎（docs/plan-2026-11-29-autoharvest-llm-triage.md §2.3 point 1）。
 *
 * 纯函数：给定候选（core [GalleryInfo]）与规则参数 [SubscriptionRuleParams]，
 * 逐谓词求值，返回 [RuleVerdict] + 短理由。无副作用、不触网、不落库——
 * 分流决策（ACCEPT→自动下载 / REJECT→记录不再评估 / AMBIGUOUS→留给功能②
 * LLM 甄别）由调用方 [SubscriptionRefreshService] 执行。
 *
 * 判定次序（先硬后软，命中即定）：
 * 1. REJECT 类谓词（硬信号明确不符即拒）：category 位掩码不符、titleRegex
 *    不匹配（含标题缺失）、uploader 不符、excludeTags 命中、language 明确
 *    不符（generateSLang 推断出且不等于规则语言）、rating 低于 minRating。
 * 2. ACCEPT 类谓词（通过项收集）：includeTags 全含、keyword 命中（标题/日文
 *    标题，大小写不敏感）、titleRegex 匹配、uploader 相符、language 相符。
 * 3. 汇总：无 REJECT 且（有 ACCEPT 通过项 或 规则本就无谓词）→ ACCEPT；
 *    有谓词但信息不足（语言/标签推断不出、标题缺失）→ AMBIGUOUS。
 *
 * 信息不足 ≠ 拒绝：列表解析常见字段缺失，硬拒会误杀；AMBIGUOUS 留给 LLM。
 */
@Component
class SubscriptionRuleEngine {

    /** 规则引擎判定结果。 */
    enum class RuleVerdict { ACCEPT, REJECT, AMBIGUOUS }

    /** 判定 + 短理由（reason 落 triage_decision.rationale，调用方截 512）。 */
    data class Verdict(val verdict: RuleVerdict, val reason: String)

    /** 对单个候选求值（纯函数；candidate.simpleLanguage 可能被现场推断填充）。 */
    fun evaluate(candidate: GalleryInfo, params: SubscriptionRuleParams): Verdict {
        val accepts = mutableListOf<String>()
        val notes = mutableListOf<String>()
        var ambiguous = false

        // ── REJECT 类谓词（先硬拒，命中即定）；通过项同步收集进 accepts ──
        // category 位掩码：params.category 是排除位掩码（前端语义），候选
        // category 落在排除位上即拒。0 = 不筛。
        val excludeMask = params.category and SiteConfig.ALL_CATEGORY
        if (excludeMask != 0) {
            if ((candidate.category and excludeMask) != 0) {
                return Verdict(RuleVerdict.REJECT, "category ${candidate.category} excluded by rule mask $excludeMask")
            }
            accepts += "category ok"
        }
        // 标题正则：非法正则按 REJECT 处理（配置错误不让它静默放行）。
        // 用 find()（子串搜索）而非 matches()（全串匹配）：规则作者写
        // "^Original .* Album" 期望的是"标题里有这个模式"，全串匹配会误拒。
        val regex = params.titleRegex?.takeIf { it.isNotBlank() }?.let { compileRegex(it) }
        if (regex != null) {
            val hay = candidate.title
            if (hay.isNullOrBlank() || !regex.matcher(hay).find()) {
                return Verdict(RuleVerdict.REJECT, "titleRegex '${params.titleRegex}' did not match")
            }
            accepts += "titleRegex"
        }
        // uploader：大小写不敏感精确匹配（规则设了才查）。
        val uploader = params.uploader?.takeIf { it.isNotBlank() }
        if (uploader != null) {
            if (candidate.uploader.isNullOrBlank() || !candidate.uploader.equals(uploader, ignoreCase = true)) {
                return Verdict(RuleVerdict.REJECT, "uploader '${candidate.uploader}' != required '$uploader'")
            }
            accepts += "uploader '$uploader'"
        }
        // excludeTags：任一命中即拒；全不中则是正向通过项。
        val tags = candidate.simpleTags?.toSet() ?: emptySet()
        val excluded = params.excludeTags.firstOrNull { it.isNotBlank() && tags.contains(it) }
        if (excluded != null) {
            return Verdict(RuleVerdict.REJECT, "excluded tag '$excluded' present")
        }
        if (params.excludeTags.any { it.isNotBlank() }) accepts += "no excluded tags"
        // rating：低于 minRating 即拒（未评分 rating=0，minRating>0 时同样拒）。
        if (params.minRating > 0) {
            if (candidate.rating < params.minRating) {
                return Verdict(RuleVerdict.REJECT, "rating ${candidate.rating} < minRating ${params.minRating}")
            }
            accepts += "rating ok"
        }

        // ── ACCEPT 类谓词（收集通过项与信息不足项） ──
        // includeTags：须全含。缺任一 → 信息不足（AMBIGUOUS）而非 REJECT。
        val missing = params.includeTags.filter { it.isNotBlank() && !tags.contains(it) }
        if (missing.isNotEmpty()) {
            ambiguous = true
            notes += "missing required tags ${missing.joinToString(",")}"
        } else if (params.includeTags.isNotEmpty()) {
            accepts += "tags ${params.includeTags.joinToString(",")}"
        }
        // keyword：标题/日文标题大小写不敏感包含。标题存在但不含 = 明确不符
        // → REJECT；标题缺失 = 信息不足 → AMBIGUOUS。
        val keyword = params.keyword?.takeIf { it.isNotBlank() }
        if (keyword != null) {
            val hit = contains(candidate.title, keyword) || contains(candidate.titleJpn, keyword)
            val anyTitle = !candidate.title.isNullOrBlank() || !candidate.titleJpn.isNullOrBlank()
            when {
                hit -> accepts += "keyword '$keyword'"
                anyTitle -> return Verdict(RuleVerdict.REJECT, "keyword '$keyword' not found in titles")
                else -> {
                    ambiguous = true
                    notes += "keyword '$keyword' unevaluated (no titles)"
                }
            }
        }
        // language：generateSLang() 从标签/标题推断 simpleLanguage；推断得出
        // 且不等于规则语言 → REJECT（明确不符）；推断不出 → AMBIGUOUS。
        val language = params.language?.takeIf { it.isNotBlank() }?.uppercase()
        if (language != null) {
            val detected = detectLanguage(candidate)
            if (detected != null) {
                if (detected == language) accepts += "language $detected"
                else return Verdict(RuleVerdict.REJECT, "language $detected != required $language")
            } else {
                ambiguous = true
                notes += "language unknown (required $language)"
            }
        }

        // ── 汇总 ──
        return when {
            params.hasNoPredicate() -> Verdict(RuleVerdict.ACCEPT, "no predicates; plain fetch")
            !ambiguous && accepts.isNotEmpty() ->
                Verdict(RuleVerdict.ACCEPT, accepts.joinToString("; "))
            else ->
                Verdict(RuleVerdict.AMBIGUOUS, (accepts + notes).joinToString("; ").ifEmpty { "insufficient signal" })
        }
    }

    private fun contains(text: String?, keyword: String): Boolean =
        text != null && text.contains(keyword, ignoreCase = true)

    /** 非法正则不静默放行：抛出由调用方按 REJECT 处理（配置错误可见）。 */
    private fun compileRegex(pattern: String): Pattern =
        Pattern.compile(pattern, Pattern.CASE_INSENSITIVE)

    /** 语言探测：优先已有 simpleLanguage；为空时 generateSLang() 现场推断。 */
    private fun detectLanguage(candidate: GalleryInfo): String? {
        candidate.simpleLanguage?.takeIf { it.isNotBlank() }?.let { return it.uppercase() }
        return runCatching { candidate.generateSLang(); candidate.simpleLanguage?.uppercase() }.getOrNull()
    }
}

/** [SubscriptionRuleParams] 的无谓词检测（规则只是拉取流，无筛选意图）。 */
private fun SubscriptionRuleParams.hasNoPredicate(): Boolean =
    keyword.isNullOrBlank() && category == 0 && minRating == 0 &&
        language.isNullOrBlank() && uploader.isNullOrBlank() &&
        includeTags.none { it.isNotBlank() } && excludeTags.none { it.isNotBlank() } &&
        titleRegex.isNullOrBlank()