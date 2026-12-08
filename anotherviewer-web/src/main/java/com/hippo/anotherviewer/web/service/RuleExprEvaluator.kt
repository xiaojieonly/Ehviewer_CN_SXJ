package com.hippo.anotherviewer.web.service

import com.hippo.anotherviewer.client.SiteConfig
import com.hippo.anotherviewer.client.data.GalleryInfo
import com.hippo.anotherviewer.web.dto.RuleExpr
import com.hippo.anotherviewer.web.dto.Predicate
import org.springframework.stereotype.Component
import java.util.regex.Pattern

/**
 * [RuleExpr] 的三值（Kleene）求值器。
 *
 * ## 为什么必须三值
 *
 * 订阅候选来自列表页，而列表页的字段经常缺失：
 *
 * - `simpleTags` 只带**标签预览子集**（实测 9–12 个），不是该画廊的全部标签；
 * - `title`/`titleJpn` 可能为空；
 * - `pages` 未知（0）；
 * - 语言靠标签/标题推断，可能推断不出。
 *
 * 如果把这些一律当成 FALSE，`not(tag "x")` 会在**没有标签数据**的候选上
 * 判成 TRUE —— 也就是「排除某项」的规则反而放行了最需要拦的那些。所以缺数据
 * 必须是 UNKNOWN，且 `not(UNKNOWN)` 仍然是 UNKNOWN。
 *
 * ## 三值真值表
 *
 * | 运算 | 规则 |
 * |---|---|
 * | `and` | 任一 FALSE → FALSE；否则有 UNKNOWN → UNKNOWN；否则 TRUE |
 * | `or`  | 任一 TRUE → TRUE；否则有 UNKNOWN → UNKNOWN；否则 FALSE |
 * | `not` | TRUE↔FALSE；**UNKNOWN → UNKNOWN** |
 *
 * 最终映射到规则判定：TRUE → ACCEPT，FALSE → REJECT，UNKNOWN → AMBIGUOUS
 * （由规则的 `ambiguousPolicy` 决定收不收）。
 */
@Component
class RuleExprEvaluator {

    /** 三值真值。 */
    enum class Tri { TRUE, FALSE, UNKNOWN }

    /** 求值结果 + 可读理由（写进 `triage_decision.rationale`）。 */
    data class ExprResult(val value: Tri, val reason: String)

    /** 只取值（多数调用方只关心真假）。 */
    fun evaluate(candidate: GalleryInfo, expr: RuleExpr): Tri =
        evaluateWithReason(candidate, expr).value

    fun evaluateWithReason(candidate: GalleryInfo, expr: RuleExpr): ExprResult =
        eval(candidate, expr)

    private fun eval(candidate: GalleryInfo, expr: RuleExpr): ExprResult = when (expr) {
        is RuleExpr.And -> evalAnd(candidate, expr.of)
        is RuleExpr.Or -> evalOr(candidate, expr.of)
        is RuleExpr.Not -> {
            val inner = eval(candidate, expr.of)
            val flipped = when (inner.value) {
                Tri.TRUE -> Tri.FALSE
                Tri.FALSE -> Tri.TRUE
                // 关键：不确定取反仍是不确定。翻成 TRUE 会让否定谓词在缺数据时放行。
                Tri.UNKNOWN -> Tri.UNKNOWN
            }
            ExprResult(flipped, "not(${inner.reason})")
        }
        is RuleExpr.Pred -> evalPredicate(candidate, expr.pred)
    }

    private fun evalAnd(candidate: GalleryInfo, children: List<RuleExpr>): ExprResult {
        if (children.isEmpty()) return ExprResult(Tri.TRUE, "and()")
        var sawUnknown = false
        var unknownReason = ""
        for (child in children) {
            val r = eval(candidate, child)
            when (r.value) {
                // 短路：一个明确的假就够定案，且只报这一条（理由链过长会被截断）。
                Tri.FALSE -> return ExprResult(Tri.FALSE, r.reason)
                Tri.UNKNOWN -> {
                    sawUnknown = true
                    if (unknownReason.isEmpty()) unknownReason = r.reason
                }
                Tri.TRUE -> Unit
            }
        }
        return if (sawUnknown) {
            ExprResult(Tri.UNKNOWN, unknownReason)
        } else {
            // 全部满足：给一句概括，不逐条铺开（叶子数可能很多）。
            ExprResult(Tri.TRUE, "全部 ${children.size} 个条件均满足")
        }
    }

    private fun evalOr(candidate: GalleryInfo, children: List<RuleExpr>): ExprResult {
        if (children.isEmpty()) return ExprResult(Tri.FALSE, "or()")
        val misses = mutableListOf<String>()
        var sawUnknown = false
        var unknownReason = ""
        for (child in children) {
            val r = eval(candidate, child)
            when (r.value) {
                // 命中即定案：只报这一条，不把前面所有未命中的理由也铺出来。
                // 完整的理由链会让 rationale 超过 512 字符被截断，读者反而
                // 看不到到底是哪一条命中——那正是这条日志唯一的价值。
                Tri.TRUE -> return ExprResult(Tri.TRUE, r.reason)
                Tri.UNKNOWN -> {
                    sawUnknown = true
                    if (unknownReason.isEmpty()) unknownReason = r.reason
                }
                Tri.FALSE -> misses += r.reason
            }
        }
        return if (sawUnknown) {
            ExprResult(Tri.UNKNOWN, unknownReason)
        } else {
            // 全未命中：只报第一个，避免刷屏（512 字符装不下 7 条）。
            ExprResult(Tri.FALSE, misses.firstOrNull() ?: "or() 全部未命中")
        }
    }

    private fun evalPredicate(candidate: GalleryInfo, pred: Predicate): ExprResult =
        when (pred) {
            is Predicate.Tag -> evalTag(candidate, pred.value)
            is Predicate.Uploader -> evalUploader(candidate, pred.value)
            is Predicate.Title -> evalTitle(candidate, pred.value)
            is Predicate.TitleRegex -> evalTitleRegex(candidate, pred.value)
            is Predicate.Category -> evalCategory(candidate, pred.mask)
            is Predicate.MinRating -> evalMinRating(candidate, pred.value)
            is Predicate.Language -> evalLanguage(candidate, pred.value)
            is Predicate.Pages -> evalPages(candidate, pred.min, pred.max)
        }

    private fun evalTag(candidate: GalleryInfo, wanted: String): ExprResult {
        val needle = wanted.trim()
        if (needle.isEmpty()) return ExprResult(Tri.FALSE, "tag '' 为空")
        val tags = candidate.simpleTags
        // 没有标签数据 = 判不了。这正是三值逻辑存在的理由：
        // 若这里返回 FALSE，`not(tag x)` 会在无标签候选上变成 TRUE。
        if (tags == null || tags.isEmpty()) {
            return ExprResult(Tri.UNKNOWN, "tag '$needle' 无法判定（候选无标签数据）")
        }
        val hit = tags.any { matchesTag(it, needle) }
        return ExprResult(
            if (hit) Tri.TRUE else Tri.FALSE,
            "tag '$needle' ${if (hit) "命中" else "未命中"}",
        )
    }

    /**
     * 与扁平引擎 `matchesTag` 逐字一致的匹配规则。
     *
     * 带冒号 → 整串相等（`female:yuri` 不会命中 `character:yuri`）；
     * 裸名 → 去掉命名空间后比较（`yuri` 命中任一命名空间）。
     */
    private fun matchesTag(tag: String?, wanted: String): Boolean {
        if (tag == null) return false
        val needle = wanted.trim().lowercase()
        if (needle.isEmpty()) return false
        if (needle.contains(':')) return tag.equals(needle, ignoreCase = true)
        val colon = tag.indexOf(':')
        val bare = if (colon >= 0) tag.substring(colon + 1) else tag
        return bare.equals(needle, ignoreCase = true)
    }

    private fun evalUploader(candidate: GalleryInfo, wanted: String): ExprResult {
        val uploader = candidate.uploader
        if (uploader.isNullOrBlank()) {
            return ExprResult(Tri.FALSE, "uploader '$wanted' 未匹配（候选无上传者）")
        }
        val hit = uploader.equals(wanted.trim(), ignoreCase = true)
        return ExprResult(
            if (hit) Tri.TRUE else Tri.FALSE,
            "uploader '$wanted' ${if (hit) "命中" else "未命中"}",
        )
    }

    private fun evalTitle(candidate: GalleryInfo, wanted: String): ExprResult {
        val needle = wanted.trim()
        val title = candidate.title
        val titleJpn = candidate.titleJpn
        // 两个标题都没有 = 判不了；有标题但不含 = 明确不符。
        if (title.isNullOrBlank() && titleJpn.isNullOrBlank()) {
            return ExprResult(Tri.UNKNOWN, "title '$needle' 无法判定（候选无标题）")
        }
        val hit = (!title.isNullOrBlank() && title.contains(needle, ignoreCase = true)) ||
            (!titleJpn.isNullOrBlank() && titleJpn.contains(needle, ignoreCase = true))
        return ExprResult(
            if (hit) Tri.TRUE else Tri.FALSE,
            "title '$needle' ${if (hit) "命中" else "未命中"}",
        )
    }

    private fun evalTitleRegex(candidate: GalleryInfo, pattern: String): ExprResult {
        val title = candidate.title
        // 与扁平引擎一致：标题缺失或正则非法都算明确不符（不是 UNKNOWN）。
        if (title.isNullOrBlank()) {
            return ExprResult(Tri.FALSE, "titleRegex '$pattern' 未匹配（候选无标题）")
        }
        val compiled = runCatching { Pattern.compile(pattern, Pattern.CASE_INSENSITIVE) }
            .getOrElse { return ExprResult(Tri.FALSE, "titleRegex '$pattern' 语法错误") }
        val hit = compiled.matcher(title).find()
        return ExprResult(
            if (hit) Tri.TRUE else Tri.FALSE,
            "titleRegex '$pattern' ${if (hit) "命中" else "未命中"}",
        )
    }

    private fun evalCategory(candidate: GalleryInfo, mask: Int): ExprResult {
        val effective = mask and SiteConfig.ALL_CATEGORY
        if (effective == 0) return ExprResult(Tri.TRUE, "category 未设限")
        val excluded = (candidate.category and effective) != 0
        return ExprResult(
            if (excluded) Tri.FALSE else Tri.TRUE,
            "category ${candidate.category} ${if (excluded) "落在排除位" else "未排除"}",
        )
    }

    private fun evalMinRating(candidate: GalleryInfo, required: Float): ExprResult {
        if (required <= 0f) return ExprResult(Tri.TRUE, "minRating 未设限")
        val hit = candidate.rating >= required
        return ExprResult(
            if (hit) Tri.TRUE else Tri.FALSE,
            "rating ${candidate.rating} ${if (hit) ">=" else "<"} $required",
        )
    }

    private fun evalLanguage(candidate: GalleryInfo, required: String): ExprResult {
        val wanted = normalizeLanguage(required)
        val detected = detectLanguage(candidate)
            ?: return ExprResult(Tri.UNKNOWN, "language '$required' 无法判定（推断不出）")
        val hit = detected.equals(wanted, ignoreCase = true)
        return ExprResult(
            if (hit) Tri.TRUE else Tri.FALSE,
            "language $detected ${if (hit) "==" else "!="} $wanted",
        )
    }

    private fun evalPages(candidate: GalleryInfo, min: Int, max: Int): ExprResult {
        val pages = candidate.pages
        if (pages <= 0) return ExprResult(Tri.UNKNOWN, "pages 无法判定（未知页数）")
        val aboveMin = min <= 0 || pages >= min
        val belowMax = max <= 0 || pages <= max
        val hit = aboveMin && belowMax
        return ExprResult(
            if (hit) Tri.TRUE else Tri.FALSE,
            "pages $pages ${if (hit) "在" else "不在"} [$min, ${if (max <= 0) "∞" else max}]",
        )
    }

    /** 语言推断：优先已有字段，否则现场从标签/标题推断（与扁平引擎同一套）。 */
    private fun detectLanguage(candidate: GalleryInfo): String? {
        candidate.simpleLanguage?.takeIf { it.isNotBlank() }?.let { return it.uppercase() }
        return runCatching {
            candidate.generateSLang()
            candidate.simpleLanguage?.uppercase()
        }.getOrNull()
    }

    private fun normalizeLanguage(raw: String): String =
        LANGUAGE_ALIASES[raw.trim().lowercase()] ?: raw.trim().uppercase()

    private companion object {
        /**
         * 可读语言名 → 缩写。与 `SubscriptionRuleEngine` 保持同一份映射：
         * 表达式和扁平字段必须对同一个词给出一致的判定。
         */
        val LANGUAGE_ALIASES: Map<String, String> = mapOf(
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
    }
}
