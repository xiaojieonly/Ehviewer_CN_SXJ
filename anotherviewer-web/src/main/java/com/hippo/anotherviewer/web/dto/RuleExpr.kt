package com.hippo.anotherviewer.web.dto

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonMappingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.JsonSerializer
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import com.fasterxml.jackson.databind.annotation.JsonSerialize
import com.fasterxml.jackson.databind.deser.std.StdDeserializer
import com.fasterxml.jackson.databind.ser.std.StdSerializer
import com.hippo.anotherviewer.client.SiteConfig
import java.util.regex.Pattern

/**
 * 订阅规则的布尔表达式（`SubscriptionRuleParams.expr`）。
 *
 * ## 为什么需要一棵树
 *
 * 扁平谓词只能表达「全部包含 ∧ 任一排除」。真实需求常有分支：允许多选成员、
 * 同时排除一组否定项，例如 `and(or(a1, a2), not(or(x1, x2)))`——扁平字段
 * 写不出来（includeTags 是 AND，写两个就变成「必须同时具备」）。
 *
 * 求值必须是**三值**（见 [com.hippo.anotherviewer.web.service.RuleExprEvaluator]）：
 * 列表页只带标签预览子集，字段缺席是「不知道」而不是「假」。二值化会让
 * `not(tag ntr)` 把所有缺标签的候选判成 TRUE，反向放行本该拦下的东西。
 *
 * ## JSON 形状
 *
 * 与 `web-frontend/src/utils/ruleExpr.ts` **一一对应**：
 *
 * ```
 * {"type":"and","of":[
 *    {"type":"pred","kind":"tag","value":"ns:a1"},
 *    {"type":"not","of":{"type":"or","of":[
 *        {"type":"pred","kind":"tag","value":"ns:x1"}]}}]}
 * ```
 *
 * `pred` 的载荷（`kind`/`value`/`mask`/`min`/`max`）与 `type` **同级**（扁平），
 * 而不是收在 `pred` 子对象里。这点值得单独说明：[RuleExpr.Pred] 在 Kotlin 侧
 * 只持有一个 [Predicate]，天然会被 Jackson 写成
 * `{"type":"pred","pred":{"kind":…}}`，而两处能把它摊平的注解都不可用——
 * `@JsonUnwrapped` 不能标在构造器参数上（Jackson 明确拒绝：creator property
 * + unwrapped 尚未支持），也不能摊平带 type id 的多态载荷（要么抛
 * FAIL_ON_UNWRAPPED_TYPE_IDENTIFIERS，要么得全局改 mapper 配置，而那是既有
 * 行为，不能动）。所以这里用一对显式 (de)serializer 把载荷摊平：形状与前端、
 * 与 [SubscriptionController] `/import` 报出的错误路径（`of[1].of[0].value`）
 * 保持一致，手写 JSON 的人才对得上号。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes(
    JsonSubTypes.Type(value = RuleExpr.And::class, name = "and"),
    JsonSubTypes.Type(value = RuleExpr.Or::class, name = "or"),
    JsonSubTypes.Type(value = RuleExpr.Not::class, name = "not"),
    JsonSubTypes.Type(value = RuleExpr.Pred::class, name = "pred"),
)
sealed interface RuleExpr {

    /**
     * 合取：全部为真才真。
     *
     * 空 `of` 按「没有约束」= TRUE 求值（数学上空的合取为真），但校验器会把
     * 空列表当配置错误挡住——空 and 几乎总是编辑到一半留下的残骸。
     */
    data class And(val of: List<RuleExpr> = emptyList()) : RuleExpr

    /** 析取：任一为真即真；空 `of` = FALSE（空析取为假）。 */
    data class Or(val of: List<RuleExpr> = emptyList()) : RuleExpr

    /**
     * 取反。`of` 是**单个**节点，不是数组——`not(a or b)` 要写成
     * `not(of = or(of = [a, b]))`。
     *
     * UNKNOWN 取反仍是 UNKNOWN，这是整个三值设计存在的理由。
     */
    data class Not(val of: RuleExpr) : RuleExpr

    /** 一条叶子谓词。 */
    @JsonSerialize(using = PredSerializer::class)
    @JsonDeserialize(using = PredDeserializer::class)
    data class Pred(val pred: Predicate) : RuleExpr
}

/**
 * 叶子谓词，按 `kind` 多态。
 *
 * 每个字段都留了默认值：params 是会演进的 JSON blob，缺字段时先构造出「空
 * 谓词」交给 [RuleExprValidator] 报路径，比让整个 params 反序列化失败好——
 * 后者会被调用方兜底成「全部默认值」，规则静默退化成纯拉取流。
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(value = Predicate.Tag::class, name = "tag"),
    JsonSubTypes.Type(value = Predicate.Uploader::class, name = "uploader"),
    JsonSubTypes.Type(value = Predicate.Title::class, name = "title"),
    JsonSubTypes.Type(value = Predicate.TitleRegex::class, name = "titleRegex"),
    JsonSubTypes.Type(value = Predicate.Category::class, name = "category"),
    JsonSubTypes.Type(value = Predicate.MinRating::class, name = "minRating"),
    JsonSubTypes.Type(value = Predicate.Language::class, name = "language"),
    JsonSubTypes.Type(value = Predicate.Pages::class, name = "pages"),
)
sealed interface Predicate {

    /**
     * 标签。可写命名空间全称（`female:yuri`）或裸名（`yuri`）：裸名按
     * 「任一命名空间命中即算」匹配——用户不会记得 netorare 挂在 `misc` 下。
     *
     * 标签数据缺席时求值为 UNKNOWN，不是 FALSE（见文件头）。
     */
    data class Tag(val value: String = "") : Predicate

    /** 上传者：大小写不敏感精确匹配。 */
    data class Uploader(val value: String = "") : Predicate

    /** 标题子串（`title` 或 `titleJpn`，大小写不敏感）。 */
    data class Title(val value: String = "") : Predicate

    /** 标题正则（大小写不敏感、子串搜索）；非法正则按「不匹配」处理。 */
    data class TitleRegex(val value: String = "") : Predicate

    /**
     * 分类**排除**位掩码，语义与 [SubscriptionRuleParams.category] 相同：
     * 候选 category 落在掩码位上即不通过。0 = 不筛。
     */
    data class Category(val mask: Int = 0) : Predicate

    /** 最低评分（0..5）；未评分（rating <= 0）且要求 > 0 时按不通过处理。 */
    data class MinRating(val value: Float = 0f) : Predicate

    /** 语言（ISO 码 `ZH` 或可读名 `chinese`）；探测不出时为 UNKNOWN。 */
    data class Language(val value: String = "") : Predicate

    /** 页数区间；`min`/`max` 为 0 表示该侧不限。页数未知（<= 0）时为 UNKNOWN。 */
    data class Pages(val min: Int = 0, val max: Int = 0) : Predicate
}

/**
 * [RuleExpr.Pred] → 扁平 JSON（载荷与 `type` 同级）。
 *
 * 只写字段、不写花括号与 `type`：外层 `@JsonTypeInfo(property = "type")` 的
 * 类型序列化器负责写 `{"type":"pred"` 与收尾的 `}`，这与 Jackson 给普通 bean
 * 序列化器分配的职责完全相同（bean 序列化器也只写字段）。
 */
internal class PredSerializer : StdSerializer<RuleExpr.Pred>(RuleExpr.Pred::class.java) {

    /**
     * 多态序列化入口。
     *
     * `@JsonTypeInfo` 在**嵌套位置**（比如 `And.of` 这个 List 里）走的是
     * `serializeWithType` 而不是 `serialize`。`StdSerializer` 的默认实现直接抛
     * 「Type id handling not implemented」，表现为保存带表达式的规则时 500。
     * 这里把 `type` 字段交给 Jackson 的 TypeSerializer 写，其余字段仍由
     * [serialize] 负责——两者职责与普通 bean 序列化器一致。
     */
    override fun serializeWithType(
        value: RuleExpr.Pred,
        gen: JsonGenerator,
        provider: SerializerProvider,
        typeSer: com.fasterxml.jackson.databind.jsontype.TypeSerializer,
    ) {
        // 载荷是扁平的（`kind` 与 `type` 同级），所以手写一个对象并把 `type`
        // 放在最前面；不能交给 typeSer 包一层，否则会多出一层嵌套。
        //
        // `type` 直接写字面量 "pred"：`typeSer.typeId(...)` 返回的是
        // WritableTypeId 对象（内部句柄），不是可序列化的类型名。
        gen.writeStartObject()
        gen.writeStringField("type", TYPE_ID)
        serialize(value, gen, provider)
        gen.writeEndObject()
    }

    override fun serialize(value: RuleExpr.Pred, gen: JsonGenerator, provider: SerializerProvider) {
        when (val predicate = value.pred) {
            is Predicate.Tag -> {
                gen.writeStringField("kind", "tag")
                gen.writeStringField("value", predicate.value)
            }

            is Predicate.Uploader -> {
                gen.writeStringField("kind", "uploader")
                gen.writeStringField("value", predicate.value)
            }

            is Predicate.Title -> {
                gen.writeStringField("kind", "title")
                gen.writeStringField("value", predicate.value)
            }

            is Predicate.TitleRegex -> {
                gen.writeStringField("kind", "titleRegex")
                gen.writeStringField("value", predicate.value)
            }

            is Predicate.Language -> {
                gen.writeStringField("kind", "language")
                gen.writeStringField("value", predicate.value)
            }

            is Predicate.Category -> {
                gen.writeStringField("kind", "category")
                gen.writeNumberField("mask", predicate.mask)
            }

            is Predicate.MinRating -> {
                gen.writeStringField("kind", "minRating")
                gen.writeNumberField("value", predicate.value)
            }

            is Predicate.Pages -> {
                gen.writeStringField("kind", "pages")
                gen.writeNumberField("min", predicate.min)
                gen.writeNumberField("max", predicate.max)
            }
        }
    }

    private companion object {
        /** 与 `@JsonSubTypes.Type(name = "pred")` 必须一致。 */
        const val TYPE_ID = "pred"
    }
}

/**
 * 扁平 JSON → [RuleExpr.Pred]。
 *
 * 顺带接受 `{"pred":{…}}` 的嵌套写法：手写 JSON 的人多包一层不该让整条规则
 * 变成「读不懂」——反序列化失败会被 `parseParams` 的兜底吞成纯拉取流，那是最
 * 难查的故障。真正坏掉的形状（`kind` 缺失、未知 `kind`）仍然抛异常，交给
 * [SubscriptionController] 的 `/import` 或调用方的 `runCatching`。
 */
internal class PredDeserializer : StdDeserializer<RuleExpr.Pred>(RuleExpr.Pred::class.java) {

    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): RuleExpr.Pred {
        val node = ctxt.readValue(p, JsonNode::class.java)
        val payload = node.get("pred")?.takeIf { it.isObject } ?: node
        if (!payload.isObject) {
            throw JsonMappingException.from(p, "pred node must be a JSON object")
        }
        val predicate = ctxt.readTreeAsValue(payload, Predicate::class.java)
            ?: throw JsonMappingException.from(p, "pred node must carry a 'kind'")
        return RuleExpr.Pred(predicate)
    }
}

/**
 * 一条校验问题。
 *
 * [path] 是 JSON-ish 的位置（`of[1].of[0].value`，根节点为 `（根）`）：表单只有
 * 一个 JSON 文本框，用户改的是自己手写的树，只说「表达式不合法」等于让他逐层
 * 自己找。与前端 `validateRuleExpr` 的路径口径一致。
 */
data class ExprProblem(val path: String, val message: String)

/**
 * 表达式结构校验（提交前挡住明显写坏的树）。
 *
 * 校验口径与前端 `web-frontend/src/utils/ruleExpr.ts` 对齐：深度 ≤ 8、
 * 节点 ≤ 200、and/or 非空、字符串取值非空白、titleRegex 可编译、
 * category 掩码只允许低 10 位、minRating 0..5。两处同口径是刻意的——前端拦住
 * 是即时反馈，服务端拦住是不可绕过（导入 JSON 走的是 `/import`）。
 *
 * **只报结构问题，不报语义问题**（比如「这条规则永远不会命中」）：那需要站点
 * 数据才能判断，属于求值期的事。
 */
object RuleExprValidator {

    /** 默认嵌套上限（根节点算第 1 层）。 */
    const val DEFAULT_MAX_DEPTH = 8

    /** 默认节点上限——挡住手滑复制出来的巨型 JSON。 */
    const val DEFAULT_MAX_NODES = 200

    fun validate(
        expr: RuleExpr,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
        maxNodes: Int = DEFAULT_MAX_NODES,
    ): List<ExprProblem> = ExprWalker(maxDepth, maxNodes).walk(expr)
}

/** 根节点的路径展示名（空串没法说「哪里错了」）。 */
private const val ROOT_PATH = "（根）"

/** [RuleExprValidator.validate] 的顶层入口（同包内直接 `validate(expr)` 更顺手）。 */
fun validate(
    expr: RuleExpr,
    maxDepth: Int = RuleExprValidator.DEFAULT_MAX_DEPTH,
    maxNodes: Int = RuleExprValidator.DEFAULT_MAX_NODES,
): List<ExprProblem> = RuleExprValidator.validate(expr, maxDepth, maxNodes)

/**
 * 走一遍树收集问题。
 *
 * 一次收集**全部**问题而不是首个就抛：用户手写 JSON 时常常一处抄错连着错三处，
 * 逐次修一个再提交一轮太慢。深度/节点超限则就地停（继续往下只会刷屏）。
 */
private class ExprWalker(private val maxDepth: Int, private val maxNodes: Int) {

    private val problems = mutableListOf<ExprProblem>()
    private var nodes = 0

    fun walk(root: RuleExpr): List<ExprProblem> {
        visit(root, "", 1)
        return problems
    }

    private fun visit(node: RuleExpr, path: String, depth: Int) {
        if (depth > maxDepth) {
            problems += ExprProblem(pathLabel(path), "嵌套超过 $maxDepth 层")
            return
        }
        nodes += 1
        if (nodes > maxNodes) {
            problems += ExprProblem(pathLabel(path), "节点数超过 $maxNodes 个")
            return
        }
        when (node) {
            is RuleExpr.And -> visitAll(node.of, path, depth)
            is RuleExpr.Or -> visitAll(node.of, path, depth)
            is RuleExpr.Not -> visit(node.of, join(path, "of"), depth + 1)
            is RuleExpr.Pred -> visitPredicate(node.pred, path)
        }
    }

    private fun visitAll(children: List<RuleExpr>, path: String, depth: Int) {
        if (children.isEmpty()) {
            problems += ExprProblem(join(path, "of"), "不能为空数组（至少给一个子表达式）")
            return
        }
        children.forEachIndexed { index, child ->
            visit(child, "${join(path, "of")}[$index]", depth + 1)
        }
    }

    private fun visitPredicate(predicate: Predicate, path: String) {
        when (predicate) {
            is Predicate.Tag -> requireText(predicate.value, path)
            is Predicate.Uploader -> requireText(predicate.value, path)
            is Predicate.Title -> requireText(predicate.value, path)
            is Predicate.Language -> requireText(predicate.value, path)
            is Predicate.TitleRegex -> checkTitleRegex(predicate.value, path)
            is Predicate.Category -> checkCategoryMask(predicate.mask, path)
            is Predicate.MinRating -> checkMinRating(predicate.value, path)
            is Predicate.Pages -> checkPages(predicate, path)
        }
    }

    private fun requireText(value: String, path: String) {
        // 全空白与空串同罪：`"value": "   "` 是手滑，不是「匹配空格」。
        if (value.isBlank()) {
            problems += ExprProblem(join(path, "value"), "不能为空（也不能只有空白）")
        }
    }

    private fun checkTitleRegex(value: String, path: String) {
        if (value.isBlank()) {
            problems += ExprProblem(join(path, "value"), "不能为空（也不能只有空白）")
            return
        }
        // 只为验证语法编译一次：语法错的正在求值期会让这条规则永不命中，
        // 与其等下一轮刷新才发现，不如现在就报出来。
        runCatching { Pattern.compile(value) }.onFailure {
            problems += ExprProblem(join(path, "value"), "正则无法编译：${it.message}")
        }
    }

    private fun checkCategoryMask(mask: Int, path: String) {
        // 排除掩码只有 EH 的 10 个分类位，高位只可能是手滑（把 4096 当分类用了）。
        if (mask < 0 || (mask and SiteConfig.ALL_CATEGORY) != mask) {
            problems += ExprProblem(
                join(path, "mask"),
                "必须在 0..${SiteConfig.ALL_CATEGORY} 之间（只允许低 10 位）",
            )
        }
    }

    private fun checkMinRating(value: Float, path: String) {
        if (value < 0f || value > 5f) {
            problems += ExprProblem(join(path, "value"), "必须在 0..5 之间")
        }
    }

    private fun checkPages(predicate: Predicate.Pages, path: String) {
        if (predicate.min < 0) {
            problems += ExprProblem(join(path, "min"), "不能为负")
        }
        if (predicate.max < 0) {
            problems += ExprProblem(join(path, "max"), "不能为负")
        }
        // 0 表示该侧不限，所以只有两端都设了才谈单调性。
        if (predicate.min > 0 && predicate.max > 0 && predicate.min > predicate.max) {
            problems += ExprProblem(join(path, "min"), "不能大于 max（区间为空，永远不会命中）")
        }
    }

    private fun join(base: String, segment: String): String =
        if (base.isEmpty()) segment else "$base.$segment"

    private fun pathLabel(path: String): String = path.ifEmpty { ROOT_PATH }
}
