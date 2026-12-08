package com.hippo.anotherviewer.web.dto

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * `expr` 的 JSON 往返。
 *
 * 这里锁的是两个曾经真实出事的地方：
 *
 * 1. **嵌套位置的多态序列化**。`@JsonTypeInfo` 在 List（`And.of`）里走的是
 *    `serializeWithType`，而自定义 `PredSerializer` 最初没实现它，`StdSerializer`
 *    的默认实现直接抛「Type id handling not implemented」——表现是保存一条
 *    带表达式的规则时接口 500。
 * 2. **扁平载荷**。`type` 与 `kind` 必须同级（与前端 `ruleExpr.ts` 和
 *    `contracts/openapi.yaml` 的 schema 一致），不能多出一层嵌套。
 */
class RuleExprJsonTest {

    private val mapper = jacksonObjectMapper()

    private val sample = RuleExpr.And(
        listOf(
            RuleExpr.Or(
                listOf(
                    RuleExpr.Pred(Predicate.Tag("language:chinese")),
                    RuleExpr.Pred(Predicate.Tag("language:japanese")),
                ),
            ),
            RuleExpr.Not(
                RuleExpr.Or(
                    listOf(
                        RuleExpr.Pred(Predicate.Tag("misc:netorare")),
                        RuleExpr.Pred(Predicate.Tag("misc:guro")),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `serializes nested predicates without throwing`() {
        // 关键回归点：这一步在缺陷版本上会抛 InvalidDefinitionException。
        val json = mapper.writeValueAsString(sample)
        assertTrue(json.contains("\"type\":\"and\""), json)
        assertTrue(json.contains("\"type\":\"pred\""), json)
        assertTrue(json.contains("\"kind\":\"tag\""), json)
        assertTrue(json.contains("language:chinese"), json)
    }

    @Test
    fun `predicate payload is flat with type and kind side by side`() {
        val json = mapper.writeValueAsString(RuleExpr.Pred(Predicate.Tag("female:yuri")))
        // 期望恰好是 {"type":"pred","kind":"tag","value":"female:yuri"}
        assertEquals(
            "{\"type\":\"pred\",\"kind\":\"tag\",\"value\":\"female:yuri\"}",
            json,
        )
    }

    @Test
    fun `round-trips the full tree`() {
        val json = mapper.writeValueAsString(sample)
        val back = mapper.readValue<RuleExpr>(json)
        assertEquals(sample, back)
    }

    @Test
    fun `round-trips every predicate kind`() {
        val predicates = listOf(
            Predicate.Tag("female:yuri"),
            Predicate.Uploader("someone"),
            Predicate.Title("keyword"),
            Predicate.TitleRegex("^\\[A"),
            Predicate.Category(0x2),
            Predicate.MinRating(4.5f),
            Predicate.Language("chinese"),
            Predicate.Pages(10, 100),
        )
        for (p in predicates) {
            val expr = RuleExpr.Pred(p)
            val json = mapper.writeValueAsString(expr)
            val back = mapper.readValue<RuleExpr>(json)
            assertEquals(expr, back, "往返不一致：$json")
        }
    }

    @Test
    fun `serializes not with a single child`() {
        val expr = RuleExpr.Not(RuleExpr.Pred(Predicate.Tag("misc:ntr")))
        val json = mapper.writeValueAsString(expr)
        assertTrue(json.contains("\"type\":\"not\""), json)
        val back = mapper.readValue<RuleExpr>(json)
        assertEquals(expr, back)
    }

    @Test
    fun `params carrying an expr survive a JSON round trip`() {
        val params = SubscriptionRuleParams(expr = sample, ambiguousPolicy = "SKIP")
        val json = mapper.writeValueAsString(params)
        val back = mapper.readValue<SubscriptionRuleParams>(json)
        assertNotNull(back.expr)
        assertEquals(sample, back.expr)
        assertEquals("SKIP", back.ambiguousPolicy)
    }
}
