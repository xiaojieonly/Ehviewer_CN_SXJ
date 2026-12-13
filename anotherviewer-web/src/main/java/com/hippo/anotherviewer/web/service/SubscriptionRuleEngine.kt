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
 *    不匹配（含标题缺失）、uploader 不符、excludeTags 命中、excludeTagPrefixes
 *    命中（如 `language:` 前缀 = 只收原画/CG，不碰带语言的资源）、language 明确
 *    不符（generateSLang 推断出且不等于规则语言）、rating 低于 minRating。
 * 2. ACCEPT 类谓词（通过项收集）：includeTags 全含、keyword 命中（标题/日文
 *    标题，大小写不敏感）、titleRegex 匹配、uploader 相符、language 相符。
 * 3. 汇总：无 REJECT 且（有 ACCEPT 通过项 或 规则本就无谓词）→ ACCEPT；
 *    有谓词但信息不足（语言/标签推断不出、标题缺失）→ AMBIGUOUS。
 *
 * 信息不足 ≠ 拒绝：列表解析常见字段缺失，硬拒会误杀；AMBIGUOUS 留给 LLM。
 */
@Component
class SubscriptionRuleEngine(
    /** 逻辑表达式求值器（规则设了 `params.expr` 时走它）。 */
    private val exprEvaluator: RuleExprEvaluator = RuleExprEvaluator(),
) {

    /** 规则引擎判定结果。 */
    enum class RuleVerdict { ACCEPT, REJECT, AMBIGUOUS }

    /** 判定 + 短理由（reason 落 triage_decision.rationale，调用方截 512）。 */
    data class Verdict(val verdict: RuleVerdict, val reason: String)

    /**
     * 对单个候选求值（纯函数；candidate.simpleLanguage 可能被现场推断填充）。
     *
     * @param blocked 用户在移动端拉黑过的标题/上传者/标签/命名空间快照
     *   （[BlockFilterService]）；第一个谓词、最高优先级——拉黑是显式意图，
     *   不该被规则的正向条件翻盘。
     */
    fun evaluate(
        candidate: GalleryInfo,
        params: SubscriptionRuleParams,
        blocked: BlockedFilters = BlockedFilters.NONE,
    ): Verdict {
        val accepts = mutableListOf<String>()
        val notes = mutableListOf<String>()
        var ambiguous = false

        // ── 移动端拉黑（最高优先级硬拒）──
        // Android SiteFilter 的四类过滤在这里逐条复刻；命中即定，不再看规则。
        if (!blocked.isEmpty()) {
            val reason = blockReason(candidate, blocked)
            if (reason != null) return Verdict(RuleVerdict.REJECT, reason)
            accepts += "not blocked"
        }

        // ── 标签前缀硬拒（预设规范：如只收原画/CG、不收带语言标签的内容）──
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

        // ── 逻辑表达式（设置时取代扁平谓词）──
        // 三值求值：真 → ACCEPT、假 → REJECT、不确定 → AMBIGUOUS（交给 ambiguousPolicy）。
        // 拉黑仍在最前面：表达式只能决定"要不要"，不能推翻用户的显式排除。
        val expr = params.expr
        if (expr != null) {
            val result = exprEvaluator.evaluateWithReason(candidate, expr)
            return when (result.value) {
                RuleExprEvaluator.Tri.TRUE -> Verdict(RuleVerdict.ACCEPT, result.reason)
                RuleExprEvaluator.Tri.FALSE -> Verdict(RuleVerdict.REJECT, result.reason)
                RuleExprEvaluator.Tri.UNKNOWN -> Verdict(RuleVerdict.AMBIGUOUS, result.reason)
            }
        }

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
        val tags: List<String> = candidate.simpleTags?.toList().orEmpty()
        val excluded = params.excludeTags.firstOrNull { matchesTag(tags, it) }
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
        val missing = params.includeTags.filter { it.isNotBlank() && !matchesTag(tags, it) }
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
        // 规则语言接受两种写法：ISO 码 "ZH" 或可读名 "chinese"（归一化到码）。
        val language = normalizeLanguage(params.language)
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

    /**
     * 逐条复刻 Android `SiteFilter` 的四类过滤，命中返回短理由（null = 未拉黑）。
     *
     * 与 Android 的差别只有一处：那边标签还没解析时 `simpleTags` 为 null 就放行，
     * 这里同样放行——列表解析器缺标签属信息不足，不是拉黑命中。
     */
    private fun blockReason(candidate: GalleryInfo, blocked: BlockedFilters): String? {
        val title = candidate.title?.lowercase()
        if (title != null) {
            val hit = blocked.titles.firstOrNull { title.contains(it) }
            if (hit != null) return "blocked title contains '$hit'"
        }
        val uploader = candidate.uploader
        if (!uploader.isNullOrBlank() && blocked.uploaders.any { it.equals(uploader, ignoreCase = true) }) {
            return "blocked uploader '$uploader'"
        }
        val tags: List<String> = candidate.simpleTags?.toList().orEmpty()
        val blockedTag = blocked.tags.firstOrNull { matchesTag(tags, it) }
        if (blockedTag != null) return "blocked tag '$blockedTag' present"
        if (blocked.tagNamespaces.isNotEmpty()) {
            // 任一标签的命名空间落在拉黑集合即拒（不是只看第一个带冒号的标签）。
            val namespace = tags.firstNotNullOfOrNull { tag ->
                val colon = tag.indexOf(':')
                if (colon <= 0) return null
                tag.substring(0, colon).lowercase().takeIf { it in blocked.tagNamespaces }
            }
            if (namespace != null) return "blocked tag namespace '$namespace'"
        }
        return null
    }

    /**
     * 标签谓词匹配。列表解析器把标签拼成 `namespace:tag`（[GalleryListParser]
     * 第 320 行 `groupName + ":" + tag`），所以规则里既可以写全称
     * `female:yuri`，也可以只写 `yuri`——后者按「任一命名空间命中即算」匹配。
     * 只写裸名是主要用法：用户不会记得 netorare 挂在 misc 下。
     *
     * 带冒号的写法必须全串相等，避免 `misc:ntr` 之类的误配。
     */
    private fun matchesTag(tags: List<String>, wanted: String): Boolean {
        if (wanted.isBlank()) return false
        val needle = wanted.trim().lowercase()
        if (needle.contains(':')) return tags.any { it.equals(needle, ignoreCase = true) }
        return tags.any { tag ->
            val colon = tag.indexOf(':')
            val bare = if (colon >= 0) tag.substring(colon + 1) else tag
            bare.equals(needle, ignoreCase = true)
        }
    }

    /**
     * 规则语言归一化到 [GalleryInfo.S_LANG_TAGS] / [GalleryInfo.generateSLang]
     * 用的两字母码。表单给的是可读名（`chinese`），站点参数和推断结果用的是
     * `ZH` 这种缩写，直接大写比较会永不相等，两种写法都收。
     */
    private fun normalizeLanguage(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return LANGUAGE_ALIASES[value.lowercase()] ?: value.uppercase()
    }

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

/**
 * 可读语言名 → [GalleryInfo.generateSLang] 缩写。只列表单会提供的那些；
 * 大小写不敏感，命中后取缩写，未命中则原样大写（用户直接填 `ZH` 也成立）。
 */
private val LANGUAGE_ALIASES: Map<String, String> = mapOf(
    "english" to "EN",
    "chinese" to "ZH",
    "japanese" to "JP",
    "spanish" to "ES",
    "korean" to "KO",
    "russian" to "RU",
    "french" to "FR",
    "portuguese" to "PT",
    "thai" to "TH",
    "german" to "DE",
    "italian" to "IT",
    "vietnamese" to "VI",
    "polish" to "PL",
    "hungarian" to "HU",
    "dutch" to "NL",
)
