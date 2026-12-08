import { describe, expect, it } from 'vitest'
import {
  CATEGORY_MASK_MAX,
  RULE_EXPR_MAX_DEPTH,
  RULE_EXPR_MAX_NODES,
  describeRuleExpr,
  parseRuleExpr,
  validateRuleExpr,
  type RuleExpr,
} from '../ruleExpr'

/**
 * 规则表达式（params.expr）的校验与摘要。
 *
 * 重点不是「能解析合法 JSON」，而是**写错时错误里必须带路径**：表单只有一个
 * 文本框，用户改的是自己手写的 JSON，错误若只说「结构不合法」，他得自己逐层
 * 找是哪一段。所以每个失败用例都断言路径前缀。
 */

/** 便捷：解析成功或直接让测试失败（附带错误信息）。 */
function mustParse(raw: string): RuleExpr {
  const result = parseRuleExpr(raw)
  if (!result.ok) throw new Error(`预期解析成功，实际失败：${result.error}`)
  return result.value
}

/** 便捷：取失败文案（成功则让测试失败）。 */
function mustFail(raw: unknown): string {
  const text = typeof raw === 'string' ? raw : JSON.stringify(raw)
  const result = parseRuleExpr(text)
  if (result.ok) throw new Error(`预期解析失败，实际成功：${text}`)
  return result.error
}

/** 造一棵深度为 depth 的合法链（每层一个 not 包一层）。 */
function nestNot(depth: number): unknown {
  let node: unknown = { type: 'pred', kind: 'tag', value: 'ns:a1' }
  for (let i = 1; i < depth; i += 1) node = { type: 'not', of: node }
  return node
}

describe('ruleExpr 解析成功', () => {
  it('接受单个叶子谓词', () => {
    expect(mustParse('{"type":"pred","kind":"tag","value":"ns:a1"}')).toEqual({
      type: 'pred',
      kind: 'tag',
      value: 'ns:a1',
    })
  })

  it('接受带分支的表达式（多选其一 + 整组排除）', () => {
    const expr = mustParse(
      JSON.stringify({
        type: 'and',
        of: [
          { type: 'pred', kind: 'tag', value: 'ns:a1' },
          {
            type: 'not',
            of: {
              type: 'or',
              of: [
                { type: 'pred', kind: 'tag', value: 'ns:x1' },
                { type: 'pred', kind: 'tag', value: 'ns:x2' },
              ],
            },
          },
        ],
      }),
    )
    expect(expr).toMatchObject({ type: 'and' })
    expect((expr as { of: RuleExpr[] }).of).toHaveLength(2)
  })

  it('接受全部叶子 kind 的各自取值字段', () => {
    const leaves = [
      { type: 'pred', kind: 'uploader', value: 'someone' },
      { type: 'pred', kind: 'title', value: 'Original' },
      { type: 'pred', kind: 'titleRegex', value: '^\\[中文\\]' },
      { type: 'pred', kind: 'language', value: 'ZH' },
      { type: 'pred', kind: 'category', mask: 42 },
      { type: 'pred', kind: 'minRating', value: 4 },
      { type: 'pred', kind: 'pages', min: 10, max: 120 },
    ]
    for (const leaf of leaves) {
      expect(mustParse(JSON.stringify(leaf))).toEqual(leaf)
    }
  })

  it('pages 允许只给一端', () => {
    expect(mustParse('{"type":"pred","kind":"pages","min":20}')).toEqual({
      type: 'pred',
      kind: 'pages',
      min: 20,
    })
    expect(validateRuleExpr({ type: 'pred', kind: 'pages', max: 40 })).toEqual({
      ok: true,
      value: { type: 'pred', kind: 'pages', max: 40 },
    })
  })

  it('丢弃未知键（params 会随功能加新键，不该因此拒收）', () => {
    expect(
      mustParse('{"type":"pred","kind":"tag","value":"yuri","futureFlag":true}'),
    ).toEqual({ type: 'pred', kind: 'tag', value: 'yuri' })
  })

  it('接受多包一层的 {"pred":{…}}（后端 PredDeserializer 同样接受）', () => {
    expect(
      mustParse('{"type":"pred","pred":{"kind":"tag","value":"yuri"}}'),
    ).toEqual({ type: 'pred', kind: 'tag', value: 'yuri' })
  })

  it('允许非整数评分（后端是浮点评分，3.5 星也有意义）', () => {
    expect(validateRuleExpr({ type: 'pred', kind: 'minRating', value: 3.5 })).toEqual({
      ok: true,
      value: { type: 'pred', kind: 'minRating', value: 3.5 },
    })
  })

  it('边界值刚好合法：深度 8、节点 200、mask 1023、minRating 5', () => {
    expect(validateRuleExpr(nestNot(RULE_EXPR_MAX_DEPTH)).ok).toBe(true)
    expect(
      validateRuleExpr({
        type: 'and',
        of: Array.from({ length: RULE_EXPR_MAX_NODES - 1 }, (_, i) => ({
          type: 'pred',
          kind: 'tag',
          value: `t${i}`,
        })),
      }).ok,
    ).toBe(true)
    expect(validateRuleExpr({ type: 'pred', kind: 'category', mask: CATEGORY_MASK_MAX }).ok).toBe(true)
    expect(validateRuleExpr({ type: 'pred', kind: 'minRating', value: 5 }).ok).toBe(true)
  })
})

describe('ruleExpr 解析失败：JSON 与结构', () => {
  it('空文本单独报错（留空 = 不启用，调用方应先判空）', () => {
    expect(mustFail('   ')).toContain('内容为空')
  })

  it('JSON 语法错误带出解析器原文', () => {
    expect(mustFail('{ "type": "and", ')).toContain('JSON 无法解析')
  })

  it('顶层不是对象时报根路径', () => {
    expect(mustFail('[1,2,3]')).toContain('（根）')
    expect(mustFail('"tag"')).toContain('必须是对象')
  })

  it('缺 type 时点名 type 字段', () => {
    expect(mustFail({ kind: 'tag', value: 'x' })).toMatch(/^type: /)
  })

  it('未知 type 报出实际收到的值', () => {
    const error = mustFail({ type: 'xor', of: [] })
    expect(error).toContain('type:')
    expect(error).toContain('xor')
  })
})

describe('ruleExpr 失败路径必须指明位置', () => {
  it('嵌套叶子的问题报完整路径 of[1].of[0].value', () => {
    const error = mustFail({
      type: 'and',
      of: [
        { type: 'pred', kind: 'tag', value: 'ns:a1' },
        {
          type: 'or',
          of: [
            { type: 'pred', kind: 'tag', value: '' },
            { type: 'pred', kind: 'tag', value: 'ns:x2' },
          ],
        },
      ],
    })
    expect(error).toContain('of[1].of[0].value')
  })

  it('跨过 not 的路径照样指得准（not 的 of 是单对象，所以多一层 .of）', () => {
    const error = mustFail({
      type: 'and',
      of: [
        { type: 'pred', kind: 'tag', value: 'ns:a1' },
        {
          type: 'not',
          of: { type: 'pred', kind: 'titleRegex', value: '([unclosed' },
        },
      ],
    })
    expect(error).toContain('of[1].of.value')
  })

  it('数组内第二项的 kind 打错时报 of[1].kind', () => {
    const error = mustFail({
      type: 'or',
      of: [
        { type: 'pred', kind: 'tag', value: 'a' },
        { type: 'pred', kind: 'tags', value: 'b' },
      ],
    })
    expect(error).toContain('of[1].kind')
  })

  it('not 的 of 写成数组时单独提示（最常见的手滑）', () => {
    const error = mustFail({
      type: 'not',
      of: [{ type: 'pred', kind: 'tag', value: 'a' }],
    })
    expect(error).toContain('of:')
    expect(error).toContain('不是数组')
  })

  it('pages 的 min > max 指向 min', () => {
    const error = mustFail({ type: 'pred', kind: 'pages', min: 90, max: 10 })
    expect(error).toContain('min')
    expect(error).toContain('max')
  })
})

/**
 * 逐条校验规则（与后端 RuleExprValidator 同口径）。
 * 每条都断言「报错 → 路径可见」，避免回退成一句笼统的「表达式不合法」。
 */
describe('ruleExpr 校验规则', () => {
  it('and/or 的 of 必须是数组', () => {
    expect(mustFail({ type: 'and', of: {} })).toMatch(/^of: /)
  })

  it('and/or 的 of 不能为空数组', () => {
    expect(mustFail({ type: 'and', of: [] })).toContain('不能为空')
    expect(mustFail({ type: 'or', of: [] })).toContain('不能为空')
  })

  it('深度上限：第 9 层被拒，报出深层路径', () => {
    expect(validateRuleExpr(nestNot(RULE_EXPR_MAX_DEPTH)).ok).toBe(true)
    const error = mustFail(nestNot(RULE_EXPR_MAX_DEPTH + 1))
    expect(error).toContain(`嵌套超过 ${RULE_EXPR_MAX_DEPTH} 层`)
    // 路径是 of.of.of… 链，用户能照着数下去。
    expect(error).toContain('of.of')
  })

  it('节点上限：201 个节点被拒', () => {
    const error = mustFail({
      type: 'and',
      of: Array.from({ length: RULE_EXPR_MAX_NODES }, (_, i) => ({
        type: 'pred',
        kind: 'tag',
        value: `t${i}`,
      })),
    })
    expect(error).toContain(`节点数超过 ${RULE_EXPR_MAX_NODES} 个`)
  })

  it('标签/上传者/标题/语言/正则的 value 不能为空或纯空白', () => {
    for (const kind of ['tag', 'uploader', 'title', 'titleRegex', 'language']) {
      expect(mustFail({ type: 'pred', kind, value: '' })).toContain('value')
      expect(mustFail({ type: 'pred', kind, value: '   ' })).toContain('value')
    }
  })

  it('字符串取值必须是字符串类型（数字不算）', () => {
    expect(mustFail({ type: 'pred', kind: 'tag', value: 42 })).toContain('value')
  })

  it('titleRegex 无法编译时把正则错误一起报出来', () => {
    const error = mustFail({ type: 'pred', kind: 'titleRegex', value: '([unclosed' })
    expect(error).toContain('value')
    expect(error).toContain('正则')
  })

  it('category mask 必须是 0..1023 的整数', () => {
    expect(mustFail({ type: 'pred', kind: 'category', mask: -1 })).toContain('mask')
    expect(mustFail({ type: 'pred', kind: 'category', mask: 1024 })).toContain('mask')
    expect(mustFail({ type: 'pred', kind: 'category', mask: 1.5 })).toContain('mask')
    expect(mustFail({ type: 'pred', kind: 'category', mask: '42' })).toContain('mask')
  })

  it('minRating 必须在 0..5 之间且为数字', () => {
    expect(mustFail({ type: 'pred', kind: 'minRating', value: -1 })).toContain('value')
    expect(mustFail({ type: 'pred', kind: 'minRating', value: 6 })).toContain('value')
    expect(mustFail({ type: 'pred', kind: 'minRating', value: '4' })).toContain('value')
  })

  it('pages 两端都给时必须单调', () => {
    expect(validateRuleExpr({ type: 'pred', kind: 'pages', min: 1, max: 1 }).ok).toBe(true)
    expect(mustFail({ type: 'pred', kind: 'pages', min: 2, max: 1 })).toContain('max')
  })

  it('pages 两端都缺不报错（后端把缺省读成该侧不限，空约束是合法的）', () => {
    expect(validateRuleExpr({ type: 'pred', kind: 'pages' })).toEqual({
      ok: true,
      value: { type: 'pred', kind: 'pages' },
    })
  })

  it('pages 的端必须是整数', () => {
    expect(mustFail({ type: 'pred', kind: 'pages', min: 1.5 })).toContain('min')
    expect(mustFail({ type: 'pred', kind: 'pages', max: '10' })).toContain('max')
  })
})

describe('describeRuleExpr 人话摘要', () => {
  it('单个谓词', () => {
    expect(describeRuleExpr({ type: 'pred', kind: 'tag', value: 'ns:a1' })).toBe(
      '满足「tag ns:a1」',
    )
  })

  it('摘要：多选其一 + 整组排除', () => {
    const expr: RuleExpr = {
      type: 'and',
      of: [
        { type: 'pred', kind: 'tag', value: 'ns:a1' },
        {
          type: 'not',
          of: {
            type: 'or',
            of: [
              { type: 'pred', kind: 'tag', value: 'ns:x1' },
              { type: 'pred', kind: 'tag', value: 'ns:x2' },
            ],
          },
        },
      ],
    }
    expect(describeRuleExpr(expr)).toBe(
      '满足「tag ns:a1」且不满足（「tag ns:x1」或「tag ns:x2」）',
    )
  })

  it('顶层取反直接说「不满足」', () => {
    expect(describeRuleExpr({ type: 'not', of: { type: 'pred', kind: 'tag', value: 'yaoi' } })).toBe(
      '不满足「tag yaoi」',
    )
  })

  it('或分支', () => {
    expect(
      describeRuleExpr({
        type: 'or',
        of: [
          { type: 'pred', kind: 'language', value: 'ZH' },
          { type: 'pred', kind: 'language', value: 'ZH_hans' },
        ],
      }),
    ).toBe('满足（「language ZH」或「language ZH_hans」）')
  })

  it('单子节点的 or 不加多余括号', () => {
    expect(
      describeRuleExpr({ type: 'or', of: [{ type: 'pred', kind: 'uploader', value: 'me' }] }),
    ).toBe('满足「uploader me」')
  })

  it('每类叶子都有可读形态（含正则、掩码、评分、页数）', () => {
    expect(describeRuleExpr({ type: 'pred', kind: 'titleRegex', value: '^\\[中文\\]' })).toBe(
      '满足「titleRegex /^\\[中文\\]/」',
    )
    expect(describeRuleExpr({ type: 'pred', kind: 'category', mask: 42 })).toBe(
      '满足「category 掩码 42」',
    )
    expect(describeRuleExpr({ type: 'pred', kind: 'minRating', value: 4 })).toBe(
      '满足「minRating ≥ 4」',
    )
    expect(describeRuleExpr({ type: 'pred', kind: 'pages', min: 10, max: 120 })).toBe(
      '满足「pages 10–120 页」',
    )
    expect(describeRuleExpr({ type: 'pred', kind: 'pages', min: 10 })).toBe(
      '满足「pages ≥ 10 页」',
    )
    expect(describeRuleExpr({ type: 'pred', kind: 'pages', max: 10 })).toBe(
      '满足「pages ≤ 10 页」',
    )
  })

  it('深层嵌套仍读得通（括号保持可辨）', () => {
    const expr: RuleExpr = {
      type: 'not',
      of: {
        type: 'and',
        of: [
          { type: 'pred', kind: 'tag', value: 'a' },
          { type: 'not', of: { type: 'pred', kind: 'tag', value: 'b' } },
        ],
      },
    }
    expect(describeRuleExpr(expr)).toBe('不满足（「tag a」且不满足「tag b」）')
  })
})
