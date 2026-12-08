/**
 * 订阅规则的布尔表达式（后端 `params.expr`）——类型、校验与人话摘要。
 *
 * 为什么需要这一层：扁平谓词只能表达「全部包含 ∧ 任一排除」，分支需求
 * （允许多选成员、同时排除一组否定项）写不出来——需要一条表达式：
 * `and(or(a1, a2), not(or(x1, x2)))`。表单不提供树编辑器——用户手边就有
 * 编码 agent，直接写 JSON 更快也更准确。
 *
 * 于是本文件承担的是**写错时的责任**：提交前就把结构问题挡住，并且指出错在
 * 哪一段（`of[1].of[0].value`）。否则错误只能等下一轮刷新才暴露——用户看到的是
 * 「规则突然什么都不下了」，而不是「第 2 个分支的标签值忘了填」。
 *
 * 校验口径与后端 RuleExprValidator 对齐：深度 ≤ 8、节点 ≤ 200、and/or 非空、
 * 取值非空白、titleRegex 可编译、category 掩码 0..1023、minRating 0..5。
 */

/** 表达式允许的最大嵌套层数（根节点算第 1 层）。 */
export const RULE_EXPR_MAX_DEPTH = 8

/** 整棵树的最大节点数——挡住手滑复制出来的巨型 JSON。 */
export const RULE_EXPR_MAX_NODES = 200

/** category 谓词的掩码上限（EH 的 10 个分类位，0..1023）。 */
export const CATEGORY_MASK_MAX = 1023

/** minRating 谓词的取值范围（站点评分为 1..5 星）。 */
export const MIN_RATING_MAX = 5

/** 叶子谓词的 kind 取值。 */
export type PredicateKind =
  | 'tag'
  | 'uploader'
  | 'title'
  | 'titleRegex'
  | 'category'
  | 'minRating'
  | 'language'
  | 'pages'

/** 取字符串的谓词：tag / uploader / title / titleRegex / language 同形。 */
export interface StringPredicate {
  type: 'pred'
  kind: 'tag' | 'uploader' | 'title' | 'titleRegex' | 'language'
  value: string
}

/** 分类位掩码谓词（哪个分类该命中由后端解释，前端只搬运）。 */
export interface CategoryPredicate {
  type: 'pred'
  kind: 'category'
  mask: number
}

/** 最低评分谓词（0..5）。 */
export interface MinRatingPredicate {
  type: 'pred'
  kind: 'minRating'
  value: number
}

/** 页数区间谓词：两端都可省，省略表示该侧不限。 */
export interface PagesPredicate {
  type: 'pred'
  kind: 'pages'
  min?: number
  max?: number
}

/** 叶子谓词（布尔表达式的最小判断单元）。 */
export type Predicate = StringPredicate | CategoryPredicate | MinRatingPredicate | PagesPredicate

/** 合取：全部子表达式为真。 */
export interface AndExpr {
  type: 'and'
  of: RuleExpr[]
}

/** 析取：任一子表达式为真。 */
export interface OrExpr {
  type: 'or'
  of: RuleExpr[]
}

/** 取反：子表达式为假。注意 `of` 是**单个对象**，不是数组。 */
export interface NotExpr {
  type: 'not'
  of: RuleExpr
}

/** 布尔表达式（与后端 RuleExpr 的 JSON 形状一一对应）。 */
export type RuleExpr = AndExpr | OrExpr | NotExpr | Predicate

/** 解析/校验结果：失败时带**路径前缀**的中文说明。 */
export type RuleExprParseResult = { ok: true; value: RuleExpr } | { ok: false; error: string }

/** 字符串取值的谓词 kind（其余 kind 各有自己的取值字段）。 */
const STRING_KINDS = ['tag', 'uploader', 'title', 'titleRegex', 'language'] as const

const ALL_KINDS: readonly PredicateKind[] = [...STRING_KINDS, 'category', 'minRating', 'pages']

/** 根节点的路径展示名（空路径没法说「哪里错了」）。 */
const ROOT_PATH = '（根）'

/** 校验中断（内部用异常做短路，避免每层都返回 Result）。 */
class ExprValidationError extends Error {}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

/** 路径拼接：根节点为空串，因此首段不带点。 */
function joinPath(base: string, segment: string): string {
  return base ? `${base}.${segment}` : segment
}

/** 统一的错误文案：始终以路径开头，前端才能把「哪一段」直接指给用户。 */
function fail(path: string, message: string): never {
  throw new ExprValidationError(`${path || ROOT_PATH}: ${message}`)
}

function ensure(condition: unknown, path: string, message: string): void {
  if (!condition) fail(path, message)
}

/** 校验并归一化一条表达式；未知键丢弃（params 会随功能加新键，不该因此拒收）。 */
function createNodeValidator(): (raw: unknown, path: string, depth: number) => RuleExpr {
  let nodes = 0

  function validateNode(raw: unknown, path: string, depth: number): RuleExpr {
    if (depth > RULE_EXPR_MAX_DEPTH) {
      fail(path, `嵌套超过 ${RULE_EXPR_MAX_DEPTH} 层`)
    }
    nodes += 1
    if (nodes > RULE_EXPR_MAX_NODES) {
      fail(path, `节点数超过 ${RULE_EXPR_MAX_NODES} 个`)
    }
    if (!isPlainObject(raw)) fail(path, '必须是对象')

    const type = raw.type
    if (typeof type !== 'string') {
      fail(joinPath(path, 'type'), '缺少 type 字段（and / or / not / pred）')
    }

    switch (type) {
      case 'and':
      case 'or': {
        const of = raw.of
        if (!Array.isArray(of)) fail(joinPath(path, 'of'), '必须是数组')
        if (of.length === 0) fail(joinPath(path, 'of'), '不能为空数组（至少给一个子表达式）')
        const children = of.map((child, index) =>
          validateNode(child, `${joinPath(path, 'of')}[${index}]`, depth + 1),
        )
        return type === 'and' ? { type: 'and', of: children } : { type: 'or', of: children }
      }
      case 'not': {
        const of = raw.of
        // 契约里 not 的 of 是单个对象；写成数组是最常见的手滑，单独点出来。
        if (Array.isArray(of)) fail(joinPath(path, 'of'), 'not 的 of 必须是单个表达式对象（不是数组）')
        if (!isPlainObject(of)) fail(joinPath(path, 'of'), '必须是单个表达式对象')
        return { type: 'not', of: validateNode(of, joinPath(path, 'of'), depth + 1) }
      }
      case 'pred':
        // 兼容 `{"type":"pred","pred":{"kind":…}}`：手写时多包一层是最常见的
        // 直觉写法，后端 PredDeserializer 也接受；这里跟着收，别让能存进去的
        // 表达式在对话框里过不了。
        return validatePredicate(
          isPlainObject(raw.pred) ? { ...raw.pred, ...raw } : raw,
          path,
        )
      default:
        fail(
          joinPath(path, 'type'),
          `未知节点类型「${type}」（只能是 and / or / not / pred）`,
        )
    }
  }

  return validateNode
}

function validatePredicate(raw: Record<string, unknown>, path: string): Predicate {
  const kind = raw.kind
  if (typeof kind !== 'string' || !ALL_KINDS.includes(kind as PredicateKind)) {
    fail(joinPath(path, 'kind'), `未知谓词类型「${String(kind)}」（可用：${ALL_KINDS.join(' / ')}）`)
  }
  const predicateKind = kind as PredicateKind

  if (predicateKind === 'category') {
    const mask = raw.mask
    if (typeof mask !== 'number' || !Number.isInteger(mask)) {
      fail(joinPath(path, 'mask'), '必须是整数')
    }
    if (mask < 0 || mask > CATEGORY_MASK_MAX) {
      fail(joinPath(path, 'mask'), `必须在 0..${CATEGORY_MASK_MAX} 之间`)
    }
    return { type: 'pred', kind: 'category', mask }
  }

  if (predicateKind === 'minRating') {
    const value = raw.value
    if (typeof value !== 'number' || !Number.isFinite(value)) {
      fail(joinPath(path, 'value'), '必须是数字')
    }
    if (value < 0 || value > MIN_RATING_MAX) {
      fail(joinPath(path, 'value'), `必须在 0..${MIN_RATING_MAX} 之间`)
    }
    return { type: 'pred', kind: 'minRating', value }
  }

  if (predicateKind === 'pages') {
    return validatePages(raw, path)
  }

  const value = raw.value
  if (typeof value !== 'string') fail(joinPath(path, 'value'), '必须是字符串')
  if (!value.trim()) fail(joinPath(path, 'value'), '不能为空（也不能只有空白）')
  if (predicateKind === 'titleRegex') {
    try {
      // 编译一次只为验证：语法错的正在后端会让这条规则永不命中，宁可现在拦下。
      new RegExp(value)
    } catch (error) {
      fail(joinPath(path, 'value'), `正则无法编译：${(error as Error).message}`)
    }
  }
  return { type: 'pred', kind: predicateKind, value }
}

/** 页数区间的一端：缺省（undefined/null）不算错，非法整数则直接报路径。 */
function pageBound(value: unknown, path: string): number | undefined {
  if (value === undefined || value === null) return undefined
  ensure(typeof value === 'number' && Number.isInteger(value), path, '必须是整数')
  const bound = value as number
  ensure(bound >= 0, path, '不能为负')
  return bound
}

function validatePages(raw: Record<string, unknown>, path: string): PagesPredicate {
  const min = pageBound(raw.min, joinPath(path, 'min'))
  const max = pageBound(raw.max, joinPath(path, 'max'))
  // 两端都缺不报错：后端把「0 / 缺省」读成该侧不限，一条没有边界的 pages 只是
  // 空约束。前端在这里更严格只会让后端认可的表达式进不了对话框。
  if (min !== undefined && max !== undefined && min > max) {
    fail(joinPath(path, 'min'), '不能大于 max（区间为空，永远不会命中）')
  }

  const result: PagesPredicate = { type: 'pred', kind: 'pages' }
  if (min !== undefined) result.min = min
  if (max !== undefined) result.max = max
  return result
}

/**
 * 校验已经是对象的表达式（导入 JSON 时用：不需要再字符串化一遍）。
 * 返回归一化后的树，调用方拿到的就是可信形状。
 */
export function validateRuleExpr(value: unknown): RuleExprParseResult {
  const validateNode = createNodeValidator()
  try {
    return { ok: true, value: validateNode(value, '', 1) }
  } catch (error) {
    if (error instanceof ExprValidationError) return { ok: false, error: error.message }
    throw error
  }
}

/**
 * 文本 → 表达式。空文本单独报错：调用方（对话框）用「留空 = 不启用」的语义，
 * 应该先判空，而不是把空串当成一棵空树。
 */
export function parseRuleExpr(raw: string): RuleExprParseResult {
  if (!raw.trim()) return { ok: false, error: '内容为空（留空表示不启用表达式）' }
  let parsed: unknown
  try {
    parsed = JSON.parse(raw)
  } catch (error) {
    return { ok: false, error: `JSON 无法解析：${(error as Error).message}` }
  }
  return validateRuleExpr(parsed)
}

/* ------------------------------- 人话摘要 -------------------------------- */

function describePages(predicate: PagesPredicate): string {
  const hasMin = predicate.min !== undefined
  const hasMax = predicate.max !== undefined
  if (hasMin && hasMax) return `${predicate.min}–${predicate.max} 页`
  if (hasMin) return `≥ ${predicate.min} 页`
  if (hasMax) return `≤ ${predicate.max} 页`
  return '不限'
}

/** 单个谓词的可读片段；kind 保留英文，方便用户回去对照 JSON 改。 */
function describePredicate(predicate: Predicate): string {
  switch (predicate.kind) {
    case 'tag':
    case 'uploader':
    case 'title':
    case 'language':
      return `「${predicate.kind} ${predicate.value}」`
    case 'titleRegex':
      return `「titleRegex /${predicate.value}/」`
    case 'category':
      return `「category 掩码 ${predicate.mask}」`
    case 'minRating':
      return `「minRating ≥ ${predicate.value}」`
    case 'pages':
      return `「pages ${describePages(predicate)}」`
    default:
      // 运行时可能收到旧/新版后端的未知 kind——展示成占位而不是整页崩。
      return `「${(predicate as Predicate).kind}」`
  }
}

/**
 * 子句：可以被「不满足」修饰的一段话。
 * 复合子句自带括号，这样 `not` 直接拼接就得到 `不满足（A或B）`。
 */
function clause(expr: RuleExpr): string {
  switch (expr.type) {
    case 'pred':
      return describePredicate(expr)
    case 'not':
      return `不满足${clause(expr.of)}`
    case 'and':
      return `（${expr.of.map(clause).join('且')}）`
    case 'or':
      return `（${expr.of.map(clause).join('或')}）`
    default:
      return '（无法识别的表达式）'
  }
}

/**
 * 表达式 → 一句中文，例如
 * `满足「tag ns:a1」且不满足（「tag ns:x1」或「tag ns:x2」）`。
 *
 * 摘要只求「读一遍就知道这规则要什么」，因此不展开分类位掩码的含义——
 * 那需要查 CategoryTable，摘要里越解释越乱。
 */
export function describeRuleExpr(expr: RuleExpr): string {
  switch (expr.type) {
    case 'pred':
      return `满足${clause(expr)}`
    case 'not':
      // 顶层取反没有「满足」可加：`不满足…` 本身就是完整一句。
      return clause(expr)
    case 'and':
      return `满足${expr.of.map(clause).join('且')}`
    case 'or':
      // 单子节点的 or 加括号反而更难读（`满足（「tag x」）`）。
      return expr.of.length === 1 ? `满足${clause(expr.of[0]!)}` : `满足${clause(expr)}`
    default:
      return '（无法识别的表达式）'
  }
}
